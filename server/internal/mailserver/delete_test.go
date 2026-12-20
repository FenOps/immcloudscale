package mailserver

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/emersion/go-imap"
	"github.com/emersion/go-imap/backend"
	"github.com/emersion/go-imap/backend/memory"
	"github.com/emersion/go-imap/server"
)

// fakeMail is a mail server in memory that behaves like Gmail: a message moved to Trash leaves every folder.
type fakeMail struct {
	mu        sync.Mutex
	user      backend.User
	attrs     map[string]string // folder -> special-use attribute
	searches  []string          // the folder of each SEARCH
	moves     int
	noGroups  bool   // refuses to search for several messages at once
	stuck     string // a Message-ID that can't be moved
	closed    map[string]bool
	afterMove func()
}

func (f *fakeMail) Login(_ *imap.ConnInfo, user, pass string) (backend.User, error) {
	u, err := memory.New().Login(nil, user, pass)
	if f.user == nil {
		f.user = u
	}
	return fakeUser{f.user, f}, err
}

type fakeUser struct {
	backend.User
	f *fakeMail
}

func (u fakeUser) ListMailboxes(subscribed bool) ([]backend.Mailbox, error) {
	boxes, err := u.User.ListMailboxes(subscribed)
	for i, b := range boxes {
		boxes[i] = fakeBox{b.(*memory.Mailbox), u.f}
	}
	return boxes, err
}

func (u fakeUser) GetMailbox(name string) (backend.Mailbox, error) {
	b, err := u.User.GetMailbox(name)
	if err != nil {
		return nil, err
	}
	if u.f.closed[name] {
		return nil, errors.New("can't be opened")
	}
	return fakeBox{b.(*memory.Mailbox), u.f}, nil
}

type fakeBox struct {
	*memory.Mailbox
	f *fakeMail
}

func (b fakeBox) Info() (*imap.MailboxInfo, error) {
	info, err := b.Mailbox.Info()
	if a := b.f.attrs[b.Name()]; a != "" {
		info.Attributes = []string{a}
	}
	return info, err
}

func (b fakeBox) SearchMessages(uid bool, c *imap.SearchCriteria) ([]uint32, error) {
	b.f.mu.Lock()
	defer b.f.mu.Unlock()
	b.f.searches = append(b.f.searches, b.Name())
	if b.f.noGroups && len(c.Or) > 0 {
		return nil, errors.New("too complicated")
	}
	return b.Mailbox.SearchMessages(uid, c)
}

func (b fakeBox) MoveMessages(_ bool, set *imap.SeqSet, dest string) error {
	b.f.mu.Lock()
	defer b.f.mu.Unlock()
	b.f.moves++
	var bodies [][]byte
	for _, m := range b.Messages {
		if set.Contains(m.Uid) {
			if b.f.stuck != "" && bytes.Contains(m.Body, []byte(b.f.stuck)) {
				return errors.New("can't be moved")
			}
			bodies = append(bodies, m.Body)
		}
	}
	if err := b.CopyMessages(true, set, dest); err != nil {
		return err
	}
	boxes, _ := b.f.user.ListMailboxes(false)
	for _, x := range boxes {
		if m := x.(*memory.Mailbox); m.Name() != dest {
			m.Messages = slices.DeleteFunc(m.Messages, func(msg *memory.Message) bool {
				return slices.ContainsFunc(bodies, func(body []byte) bool { return bytes.Equal(body, msg.Body) })
			})
		}
	}
	if b.f.afterMove != nil {
		b.f.afterMove()
	}
	return nil
}

// startFake runs the server with the given folders (name -> special-use attribute) next to INBOX.
func startFake(t *testing.T, folders map[string]string) (*fakeMail, Account) {
	t.Helper()
	f := &fakeMail{attrs: folders, closed: map[string]bool{}}
	u, err := f.Login(nil, "username", "password")
	if err != nil {
		t.Fatal(err)
	}
	for name := range folders {
		if err := u.CreateMailbox(name); err != nil {
			t.Fatal(err)
		}
	}
	f.box(t, "INBOX").Messages = nil
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := server.New(f)
	s.AllowInsecureAuth = true
	s.ErrorLog = log.New(io.Discard, "", 0)
	go func() { _ = s.Serve(l) }()
	t.Cleanup(func() { _ = s.Close() })
	return f, Account{Host: "127.0.0.1", Port: l.Addr().(*net.TCPAddr).Port, Security: "None", Login: "username", Password: "password"}
}

func (f *fakeMail) box(t *testing.T, name string) *memory.Mailbox {
	t.Helper()
	b, err := f.user.GetMailbox(name)
	if err != nil {
		t.Fatal(err)
	}
	return b.(*memory.Mailbox)
}

func (f *fakeMail) add(t *testing.T, id string, folders ...string) {
	t.Helper()
	body := "Message-ID: <" + id + ">\r\nSubject: " + id + "\r\n\r\nHello\r\n"
	for _, name := range folders {
		if err := f.box(t, name).CreateMessage(nil, time.Now(), bytes.NewBufferString(body)); err != nil {
			t.Fatal(err)
		}
	}
}

const allMail, trashBox, spam = "[Gmail]/All Mail", "[Gmail]/Trash", "[Gmail]/Spam"

func gmail() map[string]string {
	return map[string]string{allMail: imap.AllAttr, trashBox: imap.TrashAttr, spam: imap.JunkAttr, "Work": "", "Family": "", "Receipts": ""}
}

func inbox(ids ...string) []Message {
	var out []Message
	for _, id := range ids {
		out = append(out, Message{Folder: "INBOX", MessageID: "<" + id + ">"})
	}
	return out
}

func names(n int) []string {
	var out []string
	for i := range n {
		out = append(out, fmt.Sprintf("m%02d@example.com", i))
	}
	return out
}

func wantGone(t *testing.T, res []error, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
	for i, e := range res {
		if e != nil {
			t.Fatalf("message %d: %v", i, e)
		}
	}
}

func TestManyMessagesAreDeletedInGroups(t *testing.T) {
	f, a := startFake(t, gmail())
	ids := names(31)
	for _, id := range ids {
		f.add(t, id, "INBOX", allMail)
	}
	f.add(t, "keep-m01@example.com", "INBOX", allMail) // contains another's ID
	res, err := Delete(context.Background(), a, inbox(ids...))
	wantGone(t, res, err)
	if n := len(f.box(t, trashBox).Messages); n != 31 {
		t.Fatalf("%d in Trash", n)
	}
	if n := len(f.box(t, "INBOX").Messages); n != 1 {
		t.Fatalf("%d left in INBOX", n)
	}
	if len(f.searches) > 2 || f.moves > 2 {
		t.Fatalf("%d searches and %d moves for 31 messages", len(f.searches), f.moves)
	}
}

func TestMessagesAlreadyGoneDontSearchEveryFolder(t *testing.T) {
	f, a := startFake(t, gmail())
	res, err := Delete(context.Background(), a, inbox(names(10)...))
	wantGone(t, res, err)
	for _, name := range []string{"Work", "Family", "Receipts", trashBox} {
		if slices.Contains(f.searches, name) {
			t.Fatalf("searched %v", f.searches)
		}
	}
	if !slices.Contains(f.searches, allMail) || !slices.Contains(f.searches, spam) {
		t.Fatalf("All Mail and Spam hold everything else, searched only %v", f.searches)
	}
}

func TestMovedMessagesAreFoundElsewhere(t *testing.T) {
	f, a := startFake(t, gmail())
	f.add(t, "archived@example.com", allMail, "Work")
	f.add(t, "junk@example.com", spam)
	res, err := Delete(context.Background(), a, inbox("archived@example.com", "junk@example.com"))
	wantGone(t, res, err)
	if n := len(f.box(t, trashBox).Messages); n != 2 {
		t.Fatalf("%d in Trash", n)
	}
}

func TestWithoutAllMailEveryFolderIsSearched(t *testing.T) {
	f, a := startFake(t, map[string]string{"Trash": "", "Work": "", "Family": ""})
	f.add(t, "moved@example.com", "Family")
	res, err := Delete(context.Background(), a, inbox("moved@example.com"))
	wantGone(t, res, err)
	if n := len(f.box(t, "Trash").Messages); n != 1 {
		t.Fatalf("%d in Trash", n)
	}
}

func TestAllMailThatCantBeOpenedIsNotTakenAsEmpty(t *testing.T) {
	f, a := startFake(t, gmail())
	f.closed[allMail] = true
	f.add(t, "labelled@example.com", allMail, "Work")
	f.add(t, "hidden@example.com", allMail)
	res, err := Delete(context.Background(), a, inbox("labelled@example.com", "hidden@example.com"))
	if err != nil || res[0] != nil || res[1] == nil {
		t.Fatalf("%v %v", res, err)
	}
}

func TestOneBadMessageDoesntStopTheOthers(t *testing.T) {
	f, a := startFake(t, gmail())
	ids := names(5)
	for _, id := range ids {
		f.add(t, id, "INBOX", allMail)
	}
	f.stuck = ids[2]
	res, err := Delete(context.Background(), a, inbox(ids...))
	if err != nil {
		t.Fatal(err)
	}
	for i, e := range res {
		if (e != nil) != (i == 2) {
			t.Fatalf("message %d: %v", i, e)
		}
	}
	if n := len(f.box(t, trashBox).Messages); n != 4 {
		t.Fatalf("%d in Trash", n)
	}
}

func TestServersThatCantSearchForSeveralAtOnce(t *testing.T) {
	f, a := startFake(t, gmail())
	f.noGroups = true
	ids := names(3)
	for _, id := range ids {
		f.add(t, id, "INBOX", allMail)
	}
	res, err := Delete(context.Background(), a, inbox(ids...))
	wantGone(t, res, err)
	if n := len(f.box(t, trashBox).Messages); n != 3 {
		t.Fatalf("%d in Trash", n)
	}
}

func TestTheSameMessageTwiceAndCopies(t *testing.T) {
	f, a := startFake(t, gmail())
	f.add(t, "twice@example.com", "INBOX", "INBOX", allMail)
	res, err := Delete(context.Background(), a, inbox("twice@example.com", "twice@example.com"))
	wantGone(t, res, err)
	if n := len(f.box(t, "INBOX").Messages); n != 0 {
		t.Fatalf("%d left in INBOX", n)
	}
}

func TestRunningOutOfTimeKeepsWhatWasDone(t *testing.T) {
	f, a := startFake(t, gmail())
	ids := names(groupSize + 5)
	for _, id := range ids {
		f.add(t, id, "INBOX", allMail)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	f.afterMove = cancel
	res, err := Delete(ctx, a, inbox(ids...))
	if err != nil {
		t.Fatal(err)
	}
	for i, e := range res {
		if (e == nil) != (i < groupSize) {
			t.Fatalf("message %d: %v", i, e)
		}
	}
}

func TestRunningOutOfTimeInAnotherFolderKeepsWhatWasDone(t *testing.T) {
	f, a := startFake(t, gmail())
	f.add(t, "archived@example.com", allMail)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	f.afterMove = cancel
	res, err := Delete(ctx, a, inbox("archived@example.com", "not-checked@example.com"))
	if err != nil || res[0] != nil || res[1] == nil {
		t.Fatalf("%v %v", res, err)
	}
}

func TestSpamThatIsntMarkedIsStillSearched(t *testing.T) {
	f, a := startFake(t, map[string]string{"All": imap.AllAttr, "Trash": imap.TrashAttr, "Junk mail": ""})
	f.add(t, "junk@example.com", "Junk mail")
	res, err := Delete(context.Background(), a, inbox("junk@example.com"))
	wantGone(t, res, err)
	if n := len(f.box(t, "Trash").Messages); n != 1 {
		t.Fatalf("%d in Trash", n)
	}
}
