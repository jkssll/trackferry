package library

import (
	"os"
	"path/filepath"
	"slices"
	"testing"

	"trackferry/internal/store"
)

func TestCueRestoresEachListSelection(t *testing.T) {
	ctx := t.Context()
	l, dir := newLib(t, map[string][]byte{"disc.wav": wave(3), "disc.cue": []byte(sheet)})
	scan(t, l, 2)
	one, two := l.index().rows[0], l.index().rows[1]
	first, second := "lib:"+one.ListPath(), "lib:"+two.ListPath()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	fav, err := l.st.Favorites(ctx)
	must(err)
	create := func(name string) int64 {
		p, err := l.st.CreateList(ctx, name)
		must(err)
		return p.ID
	}
	mixed, moved, removed, added, again := create("穿插"), create("调序"), create("删掉"), create("新加"), create("重新加")
	add := func(id int64, refs ...string) {
		var items []store.ListItem
		for _, ref := range refs {
			items = append(items, store.ListItem{Ref: ref})
		}
		_, err := l.st.AddListItems(ctx, id, items)
		must(err)
	}
	check := func(id int64, want ...string) {
		t.Helper()
		rows, err := l.st.ListItems(ctx, id)
		must(err)
		var got []string
		for _, it := range rows {
			got = append(got, it.Ref)
		}
		if !slices.Equal(got, want) {
			t.Fatalf("list %d = %v, want %v", id, got, want)
		}
	}
	add(fav.ID, "on:x", second, "on:y")
	add(mixed, "on:x", second, "on:y", first, "on:z")
	add(moved, second, "on:y")
	add(removed, first)
	add(again, second)
	p := store.PlaylistProgress{TrackID: two.ID, TrackPath: two.ListPath(), Position: 500, SessionMS: 11, SampleMS: 12}
	must(l.st.SavePlaylistProgress(ctx, "leaf", p))
	for round := range 2 {
		must(os.Remove(filepath.Join(dir, "disc.cue")))
		scan(t, l, 1)
		whole := "lib:disc.wav"
		check(fav.ID, "on:x", whole, "on:y")
		if round == 0 {
			check(mixed, "on:x", whole, "on:y", "on:z")
			for _, id := range []int64{removed, again} {
				ok, err := l.st.RemoveListItem(ctx, id, store.ListItem{Ref: whole})
				must(err)
				if !ok {
					t.Fatal("missing whole")
				}
			}
			add(added, whole)
			add(again, whole)
			items, err := l.st.ListItems(ctx, moved)
			must(err)
			slices.Reverse(items)
			_, err = l.st.ReplaceListItems(ctx, moved, items)
			must(err)
			add(mixed, "on:new")
		} else {
			check(mixed, "on:x", whole, "on:y", "on:z", "on:new")
		}
		scan(t, l, 1)
		put(t, dir, "disc.cue", []byte(sheet))
		scan(t, l, 2)
		check(fav.ID, "on:x", second, "on:y")
		check(mixed, "on:x", second, "on:y", first, "on:z", "on:new")
		check(moved, "on:y", second)
		check(removed)
		check(added, first, second)
		check(again, first, second)
		got, err := l.st.PlaylistProgress(ctx, "leaf")
		must(err)
		if got != p {
			t.Fatalf("progress after round %d = %+v, want %+v", round, got, p)
		}
	}
}

// 首轨是实体单曲时，退回整轨借用的是第二首的编号。恢复时不能给首轨。
func TestCueRestoresNumberAfterPhysicalSingle(t *testing.T) {
	l, dir := newLib(t, map[string][]byte{"disc.wav": wave(3), "disc.cue": []byte(sheet), "01 - 日出.wav": wave(1)})
	scan(t, l, 2)
	original := l.AllTracks()
	if err := os.Remove(filepath.Join(dir, "disc.cue")); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 2)
	put(t, dir, "disc.cue", []byte(sheet))
	scan(t, l, 2)
	for _, song := range original {
		if got, ok := l.Track(song.ID); !ok || got.Path != song.Path || got.Title != song.Title {
			t.Fatalf("track %d %q became %+v", song.ID, song.Title, got)
		}
	}
}

func TestCueRestoresAfterWholeMoved(t *testing.T) {
	ctx := t.Context()
	l, dir := newLib(t, map[string][]byte{"a/disc.wav": wave(3), "a/disc.cue": []byte(sheet)})
	scan(t, l, 2)
	original := l.AllTracks()
	fav, err := l.st.Favorites(ctx)
	if err != nil {
		t.Fatal(err)
	}
	ref := "lib:" + original[1].ListPath()
	if _, err := l.st.AddListItems(ctx, fav.ID, []store.ListItem{{Ref: ref}}); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(dir, "a/disc.cue")); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 1)
	if err := os.Rename(filepath.Join(dir, "a"), filepath.Join(dir, "b")); err != nil {
		t.Fatal(err)
	}
	put(t, dir, "b/disc.cue", []byte(sheet))
	scan(t, l, 2)
	for _, song := range original {
		if got, ok := l.Track(song.ID); !ok || got.Path != song.Path || got.Title != song.Title {
			t.Fatalf("track %d %q became %+v", song.ID, song.Title, got)
		}
	}
	items, err := l.st.ListItems(ctx, fav.ID)
	if err != nil || len(items) != 1 || items[0].Ref != ref {
		t.Fatal(items, err)
	}
}

// 先复制整轨、扫描，再删除旧文件。两处整轨都已入库时也要归还原编号。
func TestCueRestoresAfterWholeCopiedThenMoved(t *testing.T) {
	wav := wave(3)
	l, dir := newLib(t, map[string][]byte{"a/disc.wav": wav, "a/disc.cue": []byte(sheet)})
	scan(t, l, 2)
	original := l.AllTracks()
	if err := os.Remove(filepath.Join(dir, "a/disc.cue")); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 1)
	put(t, dir, "b/disc.wav", wav)
	scan(t, l, 2)
	if err := os.Remove(filepath.Join(dir, "a/disc.wav")); err != nil {
		t.Fatal(err)
	}
	put(t, dir, "b/disc.cue", []byte(sheet))
	for range 3 {
		scan(t, l, 2)
		for _, song := range original {
			if got, ok := l.Track(song.ID); !ok || got.Path != song.Path || got.Cue == nil || got.Cue.Local.Path != "b/disc.wav" {
				t.Fatalf("track %d became %+v", song.ID, got)
			}
		}
	}
}
