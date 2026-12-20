// Package mailserver deletes messages from a person's own mailbox over IMAP, so mail deleted in the app goes
// from their mail provider too and not only from the archive on the NAS.
package mailserver

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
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

// normID is a Message-ID without its angle brackets and spaces, for comparing.
func normID(id string) string {
	return strings.Trim(strings.TrimSpace(id), "<>")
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
		if id := normID(m.Envelope.MessageId); slices.Contains(ids, id) {
			found[id] = append(found[id], m.Uid)
		}
	}
	return found, <-done
}

// anyOf searches for any of the Message-IDs. OR takes two keys, so they're split in halves.
func anyOf(ids []string) *imap.SearchCriteria {
	crit := imap.NewSearchCriteria()
	if len(ids) == 1 {
		crit.Header.Add("Message-ID", "<"+ids[0]+">")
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
