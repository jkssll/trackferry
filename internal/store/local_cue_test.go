package store

import (
	"database/sql"
	"path/filepath"
	"slices"
	"testing"
)

// 1.31 的库只有整轨，没有 cue_assets，也没有退回整轨时的单曲选择。
func TestCueUpgradeFrom131(t *testing.T) {
	ctx := t.Context()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	path := filepath.Join(t.TempDir(), "old.db")
	raw, err := sql.Open("sqlite", path)
	must(err)
	defer raw.Close()
	old := &Store{db: raw, rd: raw}
	_, err = raw.Exec(`CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`)
	must(err)
	migrations, err := loadMigrations()
	must(err)
	for _, m := range migrations {
		if m.version <= 36 {
			must(old.apply(ctx, m))
		}
	}
	_, err = raw.Exec(`INSERT INTO tracks(id,path,root,size,mtime_ms,title,artist,album,duration_ms,format,sample_rate,bits,tagged,scan_id) VALUES(17,'disc.wav','',100,1,'整轨','','',3000,'wav',8000,16,0,1)`)
	must(err)
	fav, err := old.Favorites(ctx)
	must(err)
	pl, err := old.CreateList(ctx, "精选")
	must(err)
	for _, id := range []int64{fav.ID, pl.ID} {
		_, err = old.AddListItems(ctx, id, []ListItem{{Ref: "on:x"}, {Ref: "lib:disc.wav"}, {Ref: "on:y"}})
		must(err)
	}
	must(raw.Close())
	st, err := Open(ctx, path)
	must(err)
	defer st.Close()
	tracks := []TrackRow{{Path: "@cue/a/0.wav", Title: "日出"}, {Path: "@cue/a/8000.wav", Title: "月落"}}
	must(st.PublishCue(ctx, 2, CueChange{Asset: &CueAsset{ID: "a", Path: "disc.wav"}, From: "disc.wav", To: tracks[0].Path, Rows: tracks, Replace: map[string][]TrackRow{"disc.wav": tracks}}))
	rows, err := st.Tracks(ctx)
	must(err)
	if len(rows) != 2 || rows[0].ID != 17 || rows[0].Title != "日出" {
		t.Fatal(rows)
	}
	for _, id := range []int64{fav.ID, pl.ID} {
		items, err := st.ListItems(ctx, id)
		must(err)
		var refs []string
		for _, it := range items {
			refs = append(refs, it.Ref)
		}
		want := []string{"on:x", "lib:" + tracks[0].Path, "lib:" + tracks[1].Path, "on:y"}
		if id == fav.ID {
			slices.Reverse(want[1:3])
		}
		if !slices.Equal(refs, want) {
			t.Fatalf("list %d = %v, want %v", id, refs, want)
		}
	}
}
