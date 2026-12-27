package lists

import (
	"context"
	"testing"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/library"
	"trackferry/internal/store"
)

type fileCache struct{ library.CueCache }

func (fileCache) Scope() string { return "fixture" }

// sheetFeiniu has the first cut of a leftover sheet as its only favourite.
type sheetFeiniu struct {
	playlistLibrary
	written []string
}

func (*sheetFeiniu) Prefix() string { return library.RemotePrefix }
func (f *sheetFeiniu) Favorites(context.Context) ([]library.RemoteSong, error) {
	if len(f.written) == 1 && f.written[0] == "g1" {
		return nil, nil
	}
	return []library.RemoteSong{{GUID: "g1", Title: "小径"}}, nil
}
func (f *sheetFeiniu) Favorite(_ context.Context, guid string, _ bool) error {
	f.written = append(f.written, guid)
	return nil
}
func (f *sheetFeiniu) PutInPlaylist(_ context.Context, _, guid string, _ bool) (bool, error) {
	f.written = append(f.written, guid)
	return true, nil
}

// A recovered song that is none of the cuts streams by the GUID of the first.
// Here it can be collected; in Feiniu that would collect the first cut.
func TestFeiniuFileGUID(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	srv := &sheetFeiniu{playlistLibrary: playlistLibrary{kind: library.KindFeiniu}}
	s.Lib.Servers, s.Lib.CueCache = []library.Server{srv}, fileCache{}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(s.St.SetSetting(ctx, library.SettingOrder, library.KindFeiniu))
	rows := []store.TrackRow{
		{Path: "fn:file:autumn", StreamGUID: "g1", Title: "月落", Tagged: true, Format: "flac", FilePath: "霜桥/月落.flac", DurationMS: 310000},
		{Path: "fn:g41", GUID: "g41", Title: "小径", Tagged: true, Format: "flac", FilePath: "霜桥/小径.flac", DurationMS: 200000},
	}
	file := store.FeiniuCueFile{Key: "header", Single: "g1", Meta: audio.Meta{Duration: 310 * time.Second},
		Tracks: []store.FeiniuCueTrack{{GUID: "g1", Target: "fn:g41", Title: "小径", DurationMS: 200000}, {GUID: "g2", Title: "白桦", DurationMS: 240000}}}
	must(s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{Files: map[string]store.FeiniuCueFile{rows[0].FilePath: file}}, rows, nil))
	must(s.Lib.Load(ctx))
	song, ok := s.Lib.ByPath(rows[0].Path)
	if !ok || song.GUID != "" || song.StreamGUID != "g1" {
		t.Fatal(song)
	}
	if _, err := s.Lib.SetFavorite(ctx, song.ID, true); err != library.ErrNotRemote {
		t.Fatal(err)
	}
	if _, err := s.Remove(ctx, library.KindFeiniu+"~same", "lib:"+song.Path, song.Title, song.Artist); err != library.ErrNotRemote {
		t.Fatal(err)
	}
	_, err := s.WriteFavorites(ctx, Song{Track: song.ID}, true, nil)
	must(err)
	pl, err := s.CreateLocal(ctx, "散步")
	must(err)
	_, err = s.Put(ctx, pl.ID, Song{Track: song.ID}, true)
	must(err)
	if _, err := s.Put(ctx, library.KindFeiniu+"~same", Song{Track: song.ID}, true); err == nil {
		t.Error("the first cut went into a Feiniu playlist")
	}
	if len(srv.written) != 0 {
		t.Error("written to Feiniu as", srv.written)
	}
	_, items, err := s.Playlist(ctx, pl.ID)
	must(err)
	if len(items) != 1 || items[0].Track == nil || items[0].Track.Title != "月落" {
		t.Errorf("playlist %+v", items)
	}
	fav, err := s.Favorites(ctx)
	must(err)
	if len(fav) != 2 || fav[0].Track == nil || fav[0].Track.Title != "月落" || fav[1].Track == nil || fav[1].Track.Title != "小径" {
		t.Errorf("favourites %+v", fav)
	}
	if loc := s.FavoriteLocations(ctx, Song{Track: fav[1].Track.ID}); len(loc) != 1 || loc[0].ID != library.KindFeiniu {
		t.Fatal(loc)
	}
	// Only the user removing the real first song from Feiniu may remove its old entry.
	results, err := s.WriteFavorites(ctx, Song{Track: fav[1].Track.ID}, false, []string{library.KindFeiniu})
	must(err)
	if len(results) != 1 || results[0].Status != "changed" || len(srv.written) != 1 || srv.written[0] != "g1" {
		t.Fatal(results, srv.written)
	}
	fav, err = s.Favorites(ctx)
	must(err)
	if len(fav) != 1 || fav[0].Track == nil || fav[0].Track.ID != song.ID {
		t.Fatal(fav)
	}
}

type copyFileFeiniu struct {
	playlistLibrary
}

func (copyFileFeiniu) Prefix() string { return library.RemotePrefix }

func (copyFileFeiniu) Favorites(context.Context) ([]library.RemoteSong, error) {
	return []library.RemoteSong{{GUID: "g1", Title: "松林"}}, nil
}

func (copyFileFeiniu) PlaylistSongs(context.Context, string) ([]library.RemoteSong, error) {
	return []library.RemoteSong{{GUID: "g1", Title: "松林"}}, nil
}

func TestCopyFromServerDoesNotHijackMissingFileCut(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	srv := copyFileFeiniu{playlistLibrary: playlistLibrary{kind: library.KindFeiniu}}
	s.Lib.Servers, s.Lib.CueCache = []library.Server{srv}, fileCache{}
	if err := s.St.SetSetting(ctx, library.SettingOrder, library.KindFeiniu); err != nil {
		t.Fatal(err)
	}
	rows := []store.TrackRow{
		{Path: "fn:file:autumn", StreamGUID: "g1", Title: "秋水", Tagged: true, Format: "flac", FilePath: "雾谷/秋水.flac", DurationMS: 210000},
	}
	file := store.FeiniuCueFile{
		Key:    "header",
		Single: "g1",
		Meta:   audio.Meta{Duration: 210 * time.Second},
		Tracks: []store.FeiniuCueTrack{
			{GUID: "g1", Target: "fn:cut:pine", Title: "松林", DurationMS: 200000},
			{GUID: "g2", Title: "薄雾", DurationMS: 220000},
		},
	}
	if err := s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{
		Files: map[string]store.FeiniuCueFile{rows[0].FilePath: file},
	}, rows, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CopyFromServer(ctx); err != nil {
		t.Fatal(err)
	}
	fav, _, err := s.FavoritesView(ctx, HomeLocal)
	if err != nil || len(fav) != 1 {
		t.Fatalf("local favorites=%+v err=%v", fav, err)
	}
	if fav[0].State != StateMissing || fav[0].Track != nil || fav[0].Title != "松林" {
		t.Fatalf("missing cut became borrower in local favorites: %+v", fav[0])
	}
	pls, err := s.BrowsePlaylists(ctx, HomeLocal)
	if err != nil || len(pls) != 1 {
		t.Fatalf("local playlists=%+v err=%v", pls, err)
	}
	_, items, err := s.Playlist(ctx, pls[0].ID)
	if err != nil || len(items) != 1 {
		t.Fatalf("playlist items=%+v err=%v", items, err)
	}
	if items[0].State != StateMissing || items[0].Track != nil || items[0].Title != "松林" {
		t.Fatalf("missing cut became borrower in local playlist: %+v", items[0])
	}
}
