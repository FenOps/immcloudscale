package mailserver

import (
	"bytes"
	"context"
	"maps"
	"slices"
	"strings"
	"testing"
	"time"
)

func idsOf(m Contents) string {
	var out []string
	for f, ids := range m.Folders {
		for id := range ids {
			out = append(out, f+":"+id)
		}
	}
	slices.Sort(out)
	return strings.Join(out, ",")
}

func TestGmailIsReadFromAllMailOnly(t *testing.T) {
	f, a := startFake(t, gmail())
	f.add(t, "kept@x", allMail, "Work")
	f.add(t, "binned@x", trashBox)
	f.add(t, "junk@x", spam)
	m, err := MessageIDs(context.Background(), a)
	if err != nil {
		t.Fatal(err)
	}
	if m.All != allMail || idsOf(m) != allMail+":kept@x" {
		t.Fatalf("%q %s", m.All, idsOf(m))
	}
	if m.Oldest[allMail].IsZero() {
		t.Fatal("no date for the oldest message")
	}
}

func TestOtherMailboxesAreReadFolderByFolderButTrashAndSpam(t *testing.T) {
	f, a := startFake(t, map[string]string{"Trash": "", "Junk": `\Junk`, "Drafts": "", "Draft contracts": "", "Sent": ""})
	f.add(t, "in@x", "INBOX")
	f.add(t, "deal@x", "Draft contracts")
	f.add(t, "mine@x", "Sent")
	f.add(t, "binned@x", "Trash")
	f.add(t, "junk@x", "Junk")
	m, err := MessageIDs(context.Background(), a)
	if err != nil {
		t.Fatal(err)
	}
	if m.All != "" || idsOf(m) != "Draft contracts:deal@x,INBOX:in@x,Sent:mine@x" {
		t.Fatalf("%s", idsOf(m))
	}
	if got := slices.Sorted(maps.Keys(m.Folders)); strings.Join(got, ",") != "Draft contracts,Drafts,INBOX,Sent" {
		t.Fatalf("folders read: %v", got)
	}
	if !m.Has("<MINE@x> (sent)") || m.Has("binned@x") {
		t.Fatal("Has")
	}
}

func TestBigFoldersAreReadInBatchesAndEveryHeaderCounts(t *testing.T) {
	defer func(n int) { fetchBatch = n }(fetchBatch)
	fetchBatch = 2
	f, a := startFake(t, map[string]string{})
	for _, id := range []string{"a@x", "b@x", "c@x", "d@x", "e@x"} {
		f.add(t, id, "INBOX")
	}
	twice := "Message-ID: <f@x>\r\nMessage-ID: <F2@x>\r\n\r\nHi\r\n"
	if err := f.box(t, "INBOX").CreateMessage(nil, time.Now(), bytes.NewBufferString(twice)); err != nil {
		t.Fatal(err)
	}
	m, err := MessageIDs(context.Background(), a)
	if err != nil {
		t.Fatal(err)
	}
	if idsOf(m) != "INBOX:a@x,INBOX:b@x,INBOX:c@x,INBOX:d@x,INBOX:e@x,INBOX:f2@x,INBOX:f@x" {
		t.Fatalf("%s", idsOf(m))
	}
}

func TestAWrongPasswordIsAnErrorNotAnEmptyMailbox(t *testing.T) {
	_, a := startFake(t, gmail())
	a.Password = "wrong"
	if m, err := MessageIDs(context.Background(), a); err == nil {
		t.Fatalf("no error, %s", idsOf(m))
	}
	if _, err := StillThere(context.Background(), a, []string{"x@y"}); err == nil {
		t.Fatal("no error")
	}
}

func TestEachMissingMessageIsLookedForOnceMore(t *testing.T) {
	f, a := startFake(t, map[string]string{"Trash": "", "Archive": ""})
	f.add(t, "Old@x", "Archive")
	f.add(t, "binned@x", "Trash")
	there, err := StillThere(context.Background(), a, []string{"<Old@x> (sent)", "binned@x", "never@x"})
	if err != nil {
		t.Fatal(err)
	}
	if !there["<Old@x> (sent)"] || there["binned@x"] || there["never@x"] {
		t.Fatalf("%v", there)
	}
}

func TestMessageIDsAreComparedLoosely(t *testing.T) {
	for in, want := range map[string]string{"<A@B.c>": "a@b.c", " a@b ": "a@b", "<a@b> (comment)": "a@b", "": "", "x <a@b>": "a@b"} {
		if got := NormID(in); got != want {
			t.Errorf("NormID(%q) = %q, want %q", in, got, want)
		}
	}
}
