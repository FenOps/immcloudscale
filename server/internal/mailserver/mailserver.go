// Package mailserver deletes messages from a person's own mailbox over IMAP, so mail deleted in the app goes
// from their mail provider too and not only from the archive on the NAS.
package mailserver

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/textproto"
	"slices"
	"strings"
	"time"

	"github.com/emersion/go-imap"
	"github.com/emersion/go-imap/client"
)

// Account is how to sign in to a mailbox.
type Account struct {
	Host     string
	Port     int
	Security string // "Ssl", "StartTls" or "None" (Bichon's names)
	Login    string
	Password string
}

// Message is one message to delete: the folder it was archived from and its Message-ID header.
type Message struct {
	Folder    string
	MessageID string
}

// ErrNoMessageID is a message that can't be found again on the server (it has no Message-ID header).
var ErrNoMessageID = errors.New("this message has no Message-ID, so it can't be found on the mail server: delete it in your webmail")

// Delete removes messages from the mailbox. They go to the provider's Trash folder when it has one (Gmail
// empties it after 30 days; until then they can be restored there), otherwise they're deleted at once.
// A message that's no longer on the server counts as deleted. The result has one entry per message:
// nil when it's gone from the server. The error is for the whole mailbox (wrong password, no connection).
func Delete(ctx context.Context, a Account, msgs []Message) ([]error, error) {
	c, err := connect(ctx, a)
	if err != nil {
		return nil, err
	}
	defer c.Logout()
	trash, folders, err := trashFolder(c)
	if err != nil {
		// Not knowing whether there's a Trash must not turn "move to Trash" into deleting for good.
		return nil, fmt.Errorf("listing the folders on the mail server: %w", err)
	}
	results := make([]error, len(msgs))
	byFolder := map[string][]int{}
	for i, m := range msgs {
		// Bichon makes up "…@bichon" ids for messages that have none.
		if id := normID(m.MessageID); id == "" || strings.HasSuffix(id, "@bichon") {
			results[i] = ErrNoMessageID
			continue
		}
		byFolder[m.Folder] = append(byFolder[m.Folder], i)
	}
	for folder, idx := range byFolder {
		if _, err := c.Select(folder, false); err != nil {
			for _, i := range idx {
				results[i] = errNotFound // renamed or gone: look for it in the other folders below
			}
			continue
		}
		deleteIn(ctx, c, msgs, idx, results, folder, trash)
	}
	findMoved(ctx, c, msgs, results, folders, trash)
	return results, nil
}

// findMoved looks through the other folders for messages that weren't where they were archived (moved since).
// Each folder is opened once; after "All Mail" only Spam can hold more. Only a message that's in none of them
// counts as already deleted: one in a folder that couldn't be opened, or not looked for before time ran out,
// stays an error.
func findMoved(ctx context.Context, c *client.Client, msgs []Message, results []error, folders []folder, trash string) {
	var missing []int
	for i := range msgs {
		if errors.Is(results[i], errNotFound) {
			missing = append(missing, i)
		}
	}
	var unreadable []string
	searchedAll, spamMarked := false, slices.ContainsFunc(folders, func(f folder) bool { return f.spam })
	for _, f := range folders {
		if len(missing) == 0 || ctx.Err() != nil {
			break
		}
		if strings.EqualFold(f.name, trash) || (searchedAll && !f.spam) {
			continue
		}
		if _, err := c.Select(f.name, false); err != nil {
			unreadable = append(unreadable, f.name)
			continue
		}
		deleteIn(ctx, c, msgs, missing, results, f.name, trash)
		missing = slices.DeleteFunc(missing, func(i int) bool { return !errors.Is(results[i], errNotFound) })
		searchedAll = searchedAll || (f.all && spamMarked)
	}
	for _, i := range missing {
		switch {
		case ctx.Err() != nil:
			results[i] = fmt.Errorf("not every folder could be checked in time: %w", ctx.Err())
		case len(unreadable) > 0:
			results[i] = fmt.Errorf("couldn't check the folder %q on the mail server", unreadable[0])
		default:
			results[i] = nil // in no folder: already deleted on the server
		}
	}
}

// errNotFound: the message isn't in the selected folder.
var errNotFound = errors.New("not in this folder")

// normID is a Message-ID to search for: what's between its angle brackets (anything after them, like a
// comment, left out), without spaces.
func normID(id string) string {
	if i := strings.IndexByte(id, '<'); i >= 0 {
		id = id[i+1:]
		if j := strings.IndexByte(id, '>'); j >= 0 {
			id = id[:j]
		}
	}
	return strings.TrimSpace(id)
}

// NormID is a Message-ID as compared: [normID] in lower case. Servers and archives don't always write the
// same one the same way.
func NormID(id string) string {
	return strings.ToLower(normID(id))
}

func connect(ctx context.Context, a Account) (*client.Client, error) {
	addr := net.JoinHostPort(a.Host, fmt.Sprint(a.Port))
	d := &net.Dialer{Timeout: 20 * time.Second}
	if dl, ok := ctx.Deadline(); ok {
		d.Deadline = dl
	}
	var c *client.Client
	var err error
	switch a.Security {
	case "Ssl":
		c, err = client.DialWithDialerTLS(d, addr, &tls.Config{ServerName: a.Host})
	default:
		c, err = client.DialWithDialer(d, addr)
		if err == nil && a.Security == "StartTls" {
			err = c.StartTLS(&tls.Config{ServerName: a.Host})
		}
	}
	if err != nil {
		return nil, fmt.Errorf("connecting to %s: %w", addr, err)
	}
	c.Timeout = time.Minute
	if err := c.Login(a.Login, a.Password); err != nil {
		c.Logout()
		return nil, fmt.Errorf("signing in to %s: %w", a.Host, err)
	}
	return c, nil
}

// folder is one of the mailbox's folders. all marks the one that holds every message except spam and trash
// (Gmail's "All Mail").
type folder struct {
	name      string
	all, spam bool
}

// trashFolder is the mailbox's Trash: the one marked \Trash (Gmail's "[Gmail]/Trash" in any language),
// else a top-level folder with a usual name. "" when there's none; an error when the folders couldn't be listed.
// The folders come with the one holding all messages first.
func trashFolder(c *client.Client) (string, []folder, error) {
	ch := make(chan *imap.MailboxInfo, 50)
	done := make(chan error, 1)
	go func() { done <- c.List("", "*", ch) }()
	var named, marked string
	var all []folder
	for m := range ch {
		has := func(attr string) bool {
			return slices.ContainsFunc(m.Attributes, func(a string) bool { return strings.EqualFold(a, attr) })
		}
		if !has(imap.NoSelectAttr) {
			f := folder{name: m.Name, all: has(imap.AllAttr), spam: has(imap.JunkAttr)}
			if f.all {
				all = slices.Insert(all, 0, f)
			} else {
				all = append(all, f)
			}
		}
		if has(imap.TrashAttr) && marked == "" {
			marked = m.Name
		}
		n := strings.ToLower(m.Name)
		if p := strings.ToLower(m.Delimiter); p != "" && strings.HasPrefix(n, "inbox"+p) {
			n = strings.TrimPrefix(n, "inbox"+p) // INBOX.Trash counts as top level
		}
		if named == "" && (n == "trash" || n == "deleted items" || n == "deleted messages" || n == "bin") {
			named = m.Name
		}
	}
	if err := <-done; err != nil {
		return "", nil, err
	}
	if marked != "" {
		return marked, all, nil
	}
	return named, all, nil
}

// groupSize is how many messages are looked for and moved in one go: one by one, a few dozen take minutes.
const groupSize = 25

// errInTrash: the copies are in the Trash already, so trying again would only add more.
var errInTrash = errors.New("it's in the Trash, but also still where it was")

// deleteIn deletes the messages at idx that are in the selected folder, and sets their results.
func deleteIn(ctx context.Context, c *client.Client, msgs []Message, idx []int, results []error, folder, trash string) {
	for group := range slices.Chunk(idx, groupSize) {
		if ctx.Err() != nil {
			for _, i := range group {
				results[i] = ctx.Err() // what was done so far still counts
			}
			continue
		}
		err := deleteGroup(c, msgs, group, results, folder, trash)
		if err == nil {
			continue
		}
		if len(group) == 1 || c.State() != imap.SelectedState || errors.Is(err, errInTrash) {
			for _, i := range group {
				results[i] = err
			}
			continue
		}
		// One message may hold up the rest, or the server can't search for several: try each on its own.
		for _, i := range group {
			if results[i] = ctx.Err(); results[i] == nil {
				if err := deleteGroup(c, msgs, []int{i}, results, folder, trash); err != nil {
					results[i] = err
				}
			}
		}
	}
}

// deleteGroup deletes one group: nil or errNotFound for each message, or an error for the group.
func deleteGroup(c *client.Client, msgs []Message, group []int, results []error, folder, trash string) error {
	var ids []string
	for _, i := range group {
		ids = append(ids, normID(msgs[i].MessageID))
	}
	found, err := find(c, ids)
	if err != nil {
		return fmt.Errorf("finding it on the mail server: %w", err)
	}
	var uids []uint32
	for _, u := range found {
		uids = append(uids, u...)
	}
	if len(uids) > 0 {
		if err := remove(c, uids, folder, trash); err != nil {
			return err
		}
	}
	for n, i := range group {
		results[i] = nil
		if len(found[ids[n]]) == 0 {
			results[i] = errNotFound
		}
	}
	return nil
}

// find is the UIDs in the selected folder of the messages whose Message-ID is exactly one of [ids], by
// Message-ID. (SEARCH HEADER matches parts of words, so its answer is checked against each message's own.)
func find(c *client.Client, ids []string) (map[string][]uint32, error) {
	uids, err := c.UidSearch(anyOf(ids))
	if err != nil || len(uids) == 0 {
		return nil, err
	}
	set := new(imap.SeqSet)
	set.AddNum(uids...)
	ch := make(chan *imap.Message, len(uids))
	done := make(chan error, 1)
	go func() { done <- c.UidFetch(set, []imap.FetchItem{imap.FetchUid, imap.FetchEnvelope}, ch) }()
	found := map[string][]uint32{}
	for m := range ch {
		if m.Envelope == nil {
			continue
		}
		got := NormID(m.Envelope.MessageId)
		for _, id := range ids {
			if NormID(id) == got {
				found[id] = append(found[id], m.Uid)
			}
		}
	}
	return found, <-done
}

// anyOf searches for any of the Message-IDs. OR takes two keys, so they're split in halves.
func anyOf(ids []string) *imap.SearchCriteria {
	crit := imap.NewSearchCriteria()
	if len(ids) == 1 {
		crit.Header.Add("Message-ID", "<"+normID(ids[0])+">")
		return crit
	}
	half := len(ids) / 2
	crit.Or = [][2]*imap.SearchCriteria{{anyOf(ids[:half]), anyOf(ids[half:])}}
	return crit
}

// remove takes messages out of the selected folder: to the Trash when there is one, else for good.
func remove(c *client.Client, uids []uint32, folder, trash string) error {
	set := new(imap.SeqSet)
	set.AddNum(uids...)
	move, _ := c.Support("MOVE")
	uidplus, _ := c.Support("UIDPLUS")
	if trash != "" && !strings.EqualFold(folder, trash) {
		if move {
			if err := c.UidMove(set, trash); err != nil {
				return fmt.Errorf("moving it to %s: %w", trash, err)
			}
			return nil
		}
		if !uidplus {
			return errors.New("this mail server can't move a single message to Trash safely: delete it in your webmail")
		}
		if err := c.UidCopy(set, trash); err != nil {
			return fmt.Errorf("copying it to %s: %w", trash, err)
		}
	} else if !uidplus {
		// Plain EXPUNGE would also remove every other message marked deleted in this folder.
		return errors.New("this mail server can't delete a single message safely: delete it in your webmail")
	}
	// Delete for good (after the copy to Trash, or when there's no Trash), touching only these messages.
	err := c.UidStore(set, imap.FormatFlagsOp(imap.AddFlags, true), []any{imap.DeletedFlag}, nil)
	if err == nil {
		var status *imap.StatusResp
		if status, err = c.Execute(&uidExpunge{set}, nil); err == nil {
			err = status.Err()
		}
	}
	if err != nil && trash != "" && !strings.EqualFold(folder, trash) {
		return fmt.Errorf("%w: %w", errInTrash, err)
	}
	if err != nil {
		return fmt.Errorf("deleting it: %w", err)
	}
	return nil
}

// uidExpunge is UID EXPUNGE (RFC 4315): removes only the given messages, not others marked deleted elsewhere.
type uidExpunge struct{ set *imap.SeqSet }

func (u *uidExpunge) Command() *imap.Command {
	return &imap.Command{Name: "UID", Arguments: []any{imap.RawString("EXPUNGE"), u.set}}
}

// Check signs in and out: nil when the address, port and password work.
func Check(ctx context.Context, a Account) error {
	c, err := connect(ctx, a)
	if err != nil {
		return err
	}
	return c.Logout()
}

// Contents is what [MessageIDs] read: the Message-IDs (as [NormID] gives them) in each folder it looked in.
// All is the folder holding every message (Gmail's "All Mail") when the mailbox has one; then it's the only
// folder read.
// Oldest is, for each folder, when its oldest message arrived: a server that shows only the newest messages
// makes everything older look deleted.
type Contents struct {
	All     string
	Folders map[string]map[string]bool
	Oldest  map[string]time.Time
}

// Has is whether message [id] is in any folder that was read.
func (m Contents) Has(id string) bool {
	id = NormID(id)
	for _, ids := range m.Folders {
		if ids[id] {
			return true
		}
	}
	return false
}

// fetchBatch is how many messages' headers are asked for at a time.
var fetchBatch = 2000

// MessageIDs reads the Message-ID of every message still in the mailbox: in Gmail's "All Mail" when there is
// one, else in every folder but Trash and spam. A folder that can't be read completely is an error, never a
// smaller answer, since what's missing here is taken as deleted.
func MessageIDs(ctx context.Context, a Account) (Contents, error) {
	c, err := connect(ctx, a)
	if err != nil {
		return Contents{}, err
	}
	defer c.Logout()
	c.Timeout = 10 * time.Minute // a big batch of headers takes a while
	out, scan, err := readable(c)
	if err != nil {
		return Contents{}, err
	}
	for _, f := range scan {
		if err := ctx.Err(); err != nil {
			return Contents{}, err
		}
		ids, oldest, err := idsIn(ctx, c, f)
		if err != nil {
			return Contents{}, fmt.Errorf("reading the folder %q on the mail server: %w", f, err)
		}
		out.Folders[f] = ids
		if !oldest.IsZero() {
			out.Oldest[f] = oldest
		}
	}
	return out, nil
}

// readable is the folders [MessageIDs] reads: All Mail alone, or every folder but Trash and spam.
func readable(c *client.Client) (Contents, []string, error) {
	trash, folders, err := trashFolder(c)
	if err != nil {
		return Contents{}, nil, fmt.Errorf("listing the folders on the mail server: %w", err)
	}
	out := Contents{Folders: map[string]map[string]bool{}, Oldest: map[string]time.Time{}}
	if len(folders) > 0 && folders[0].all {
		out.All = folders[0].name
		return out, []string{out.All}, nil
	}
	var scan []string
	for _, f := range folders {
		if !f.spam && f.name != trash {
			scan = append(scan, f.name)
		}
	}
	return out, scan, nil
}

// idsIn is the Message-IDs of the messages in [folder], and when the oldest arrived. Messages are read by UID,
// [fetchBatch] at a time, so mail arriving or deleted meanwhile can't shift one out of sight; and every message
// has to answer, since one whose header can't be read would otherwise look deleted.
func idsIn(ctx context.Context, c *client.Client, folder string) (map[string]bool, time.Time, error) {
	if _, err := c.Select(folder, true); err != nil {
		return nil, time.Time{}, err
	}
	all := imap.NewSearchCriteria()
	uids, err := c.UidSearch(all)
	if err != nil {
		return nil, time.Time{}, fmt.Errorf("listing its messages: %w", err)
	}
	ids := map[string]bool{}
	var oldest time.Time
	section := &imap.BodySectionName{BodyPartName: imap.BodyPartName{Specifier: imap.HeaderSpecifier, Fields: []string{"Message-ID"}}, Peek: true}
	items := []imap.FetchItem{imap.FetchUid, imap.FetchInternalDate, section.FetchItem()}
	for batch := range slices.Chunk(uids, fetchBatch) {
		if err := ctx.Err(); err != nil {
			return nil, time.Time{}, err
		}
		set := new(imap.SeqSet)
		set.AddNum(batch...)
		ch := make(chan *imap.Message, 100)
		done := make(chan error, 1)
		go func() { done <- c.UidFetch(set, items, ch) }()
		answered := map[uint32]bool{}
		for m := range ch {
			r := m.GetBody(section)
			if r == nil || !slices.Contains(batch, m.Uid) {
				continue // a flag change another app made, not an answer
			}
			h, err := textproto.NewReader(bufio.NewReader(r)).ReadMIMEHeader()
			if err != nil && len(h) == 0 && !errors.Is(err, io.EOF) {
				continue
			}
			answered[m.Uid] = true
			for _, v := range h.Values("Message-Id") {
				if id := NormID(v); id != "" {
					ids[id] = true
				}
			}
			if !m.InternalDate.IsZero() && (oldest.IsZero() || m.InternalDate.Before(oldest)) {
				oldest = m.InternalDate
			}
		}
		if err := <-done; err != nil {
			return nil, time.Time{}, err
		}
		if len(answered) < len(batch) {
			return nil, time.Time{}, fmt.Errorf("only %d of %d messages could be read", len(answered), len(batch))
		}
	}
	return ids, oldest, nil
}

// StillThere is which of [ids] the mail server still finds, searching for each in every folder [MessageIDs]
// reads: a second look, one message at a time, before anything leaves the archive.
func StillThere(ctx context.Context, a Account, ids []string) (map[string]bool, error) {
	c, err := connect(ctx, a)
	if err != nil {
		return nil, err
	}
	defer c.Logout()
	c.Timeout = time.Minute
	_, scan, err := readable(c)
	if err != nil {
		return nil, err
	}
	there := map[string]bool{}
	for _, f := range scan {
		if _, err := c.Select(f, true); err != nil {
			return nil, fmt.Errorf("opening the folder %q on the mail server: %w", f, err)
		}
		for group := range slices.Chunk(ids, groupSize) {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			found, err := find(c, group)
			if err != nil {
				return nil, fmt.Errorf("searching the folder %q on the mail server: %w", f, err)
			}
			for id := range found {
				there[id] = true
			}
		}
	}
	return there, nil
}
