package lists

import (
	"context"
	"strconv"
	"strings"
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
	written  []string
	favReads int
}

func (*sheetFeiniu) Prefix() string { return library.RemotePrefix }
func (f *sheetFeiniu) Favorites(context.Context) ([]library.RemoteSong, error) {
	f.favReads++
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
		Tracks: []store.FeiniuCueTrack{{GUID: "g1", Target: "fn:g41", Title: "小径", DurationMS: 200000, Favorite: true}, {GUID: "g2", Title: "白桦", DurationMS: 240000}}}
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
	readsBefore := srv.favReads
	if on, err := s.IsFavorite(ctx, Song{Track: fav[1].Track.ID}); err != nil || !on {
		t.Fatalf("expected target heart on when leftover cut is favourited: on=%v err=%v", on, err)
	}
	if loc := s.FavoriteLocations(ctx, Song{Track: fav[1].Track.ID}); len(loc) != 1 || loc[0].ID != library.KindFeiniu {
		t.Fatal(loc)
	}
	if srv.favReads != readsBefore {
		t.Fatalf("heart/location check should not fetch Feiniu favourites: got %d extra calls", srv.favReads-readsBefore)
	}
	// Only the user removing the real first song from Feiniu may remove its old entry.
	results, err := s.WriteFavorites(ctx, Song{Track: fav[1].Track.ID}, false, []string{library.KindFeiniu})
	must(err)
	if len(results) != 1 || results[0].Status != "changed" || len(srv.written) != 1 || srv.written[0] != "g1" {
		t.Fatal(results, srv.written)
	}
	readsAfter := srv.favReads
	if on, err := s.IsFavorite(ctx, Song{Track: fav[1].Track.ID}); err != nil || on {
		t.Fatalf("expected target heart cleared after removal: on=%v err=%v", on, err)
	}
	if loc := s.FavoriteLocations(ctx, Song{Track: fav[1].Track.ID}); len(loc) != 0 {
		t.Fatalf("expected empty locations after removal, got %+v", loc)
	}
	if srv.favReads != readsAfter {
		t.Fatalf("post-removal check should not fetch Feiniu favourites: got %d extra calls", srv.favReads-readsAfter)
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

func TestFeiniuFilePlaylistFallsBackAfterMove(t *testing.T) {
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

	orig := store.TrackRow{
		Path:       "fn:file:hanlu",
		StreamGUID: "g1",
		Title:      "寒露",
		Artist:     "青岚",
		Tagged:     true,
		Format:     "flac",
		FilePath:   "溪谷/寒露.flac",
		DurationMS: 210000,
	}
	unverifiedWAV := store.TrackRow{
		Path:       "fn:file:unverified",
		StreamGUID: "g3",
		Title:      "霜降",
		Artist:     "青岚",
		Tagged:     true,
		Format:     "wav",
		FilePath:   "溪谷/霜降.wav",
		DurationMS: 205000,
	}
	files := map[string]store.FeiniuCueFile{
		orig.FilePath: {
			Key:      "hdr-hanlu",
			Single:   "g1",
			SongPath: orig.Path,
			Meta:     audio.Meta{Duration: 210 * time.Second},
			Tracks: []store.FeiniuCueTrack{
				{GUID: "g1", Target: "fn:cut:bailu", Title: "白露", DurationMS: 200000, TrackNo: 1},
				{GUID: "g2", Target: "fn:cut:shuangjiang", Title: "谷雨", DurationMS: 240000, TrackNo: 2},
			},
		},
		unverifiedWAV.FilePath: {
			Key:      "hdr-wav",
			Single:   "g3",
			SongPath: unverifiedWAV.Path,
			Meta:     audio.Meta{Duration: 205 * time.Second},
			Tracks: []store.FeiniuCueTrack{
				{GUID: "g3", Target: "fn:cut:wav1", Title: "霜降", DurationMS: 205000, TrackNo: 1},
			},
		},
	}
	must(s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{Files: files}, []store.TrackRow{orig, unverifiedWAV}, nil))
	must(s.Lib.Load(ctx))

	before, ok := s.Lib.ByPath(orig.Path)
	if !ok {
		t.Fatal("missing recovered track")
	}
	pl, err := s.CreateLocal(ctx, "秋夜")
	must(err)
	if _, err := s.Put(ctx, pl.ID, Song{Track: before.ID}, true); err != nil {
		t.Fatal(err)
	}
	// 同一歌单里放一条 fn:cut: 缺歌占位和一条未通过 WAV 校验的条目，均不得因 Locate 猜歌。
	plID, err := strconv.ParseInt(strings.TrimPrefix(pl.ID, "local:"), 10, 64)
	must(err)
	if _, err := s.St.AddListItems(ctx, plID, []store.ListItem{
		{Ref: "lib:fn:cut:bailu", Title: "白露", Artist: "青岚", DurationMS: 200000},
		{Ref: "lib:" + unverifiedWAV.Path, Title: "霜降", Artist: "青岚", DurationMS: 205000},
	}); err != nil {
		t.Fatal(err)
	}

	// 寒露移走改名后变为 fn:g99；另在库里放同名“白露”“霜降”验证缺歌和证据不足仍不猜歌。
	moved := []store.TrackRow{
		{Path: "fn:g99", GUID: "g99", Title: "寒露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "归档/寒露.flac", DurationMS: 210000},
		{Path: "fn:g98", GUID: "g98", Title: "白露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "别处/白露.flac", DurationMS: 200000},
		{Path: "fn:g97", GUID: "g97", Title: "霜降", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "别处/霜降.flac", DurationMS: 205000},
	}
	must(s.St.DropTracks(ctx, []int64{before.ID}))
	must(s.St.SaveTracks(ctx, 2, moved, nil))
	must(s.Lib.Load(ctx))

	_, items, err := s.Playlist(ctx, pl.ID)
	must(err)
	if len(items) != 3 {
		t.Fatalf("unexpected items: %+v", items)
	}
	if items[0].State != StateLibrary || items[0].Track == nil || items[0].Track.Path != "fn:g99" {
		t.Fatalf("moved fn:file: track did not fall back to Locate: %+v", items[0])
	}
	if items[1].State != StateMissing || items[1].Track != nil {
		t.Fatalf("fn:cut: missing placeholder guessed a track: %+v", items[1])
	}
	if items[2].State != StateMissing || items[2].Track != nil {
		t.Fatalf("unverified WAV in index guessed a track: %+v", items[2])
	}
}

type feiniuFavStub struct {
	playlistLibrary
	remote   []library.RemoteSong
	favReads int
	deleted  []string
}

func (*feiniuFavStub) Prefix() string { return library.RemotePrefix }
func (f *feiniuFavStub) Favorites(context.Context) ([]library.RemoteSong, error) {
	f.favReads++
	return f.remote, nil
}
func (f *feiniuFavStub) Favorite(_ context.Context, guid string, on bool) error {
	if !on {
		f.deleted = append(f.deleted, guid)
	}
	return nil
}

func TestFeiniuUnfavoriteTruncatedAndDeduped(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	// 模拟飞牛收藏列表因 6000 首截断漏掉 g41，且翻页重复返回两次旧分轨 g1。
	srv := &feiniuFavStub{
		playlistLibrary: playlistLibrary{kind: library.KindFeiniu},
		remote: []library.RemoteSong{
			{GUID: "g1", Title: "白露"},
			{GUID: "g1", Title: "白露"},
			{GUID: "other", Title: "远山"},
		},
	}
	s.Lib.Servers, s.Lib.CueCache = []library.Server{srv}, fileCache{}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(s.St.SetSetting(ctx, library.SettingOrder, library.KindFeiniu))

	rows := []store.TrackRow{
		{Path: "fn:file:hanlu", StreamGUID: "g1", Title: "寒露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "溪谷/寒露.flac", DurationMS: 210000},
		{Path: "fn:g41", GUID: "g41", Title: "白露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "溪谷/白露.flac", DurationMS: 200000, Favorite: true},
	}
	file := store.FeiniuCueFile{
		Key:      "hdr-hanlu",
		Single:   "g1",
		SongPath: rows[0].Path,
		Meta:     audio.Meta{Duration: 210 * time.Second},
		Tracks: []store.FeiniuCueTrack{
			{GUID: "g1", Target: "fn:g41", Title: "白露", DurationMS: 200000, TrackNo: 1, Favorite: true},
			{GUID: "g2", Target: "fn:cut:shuangjiang", Title: "霜降", DurationMS: 240000, TrackNo: 2},
		},
	}
	must(s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{
		Files: map[string]store.FeiniuCueFile{rows[0].FilePath: file},
	}, rows, nil))
	must(s.Lib.Load(ctx))

	real, ok := s.Lib.ByPath("fn:g41")
	if !ok || !real.Favorite {
		t.Fatalf("unexpected real track: %+v ok=%v", real, ok)
	}

	results, err := s.WriteFavorites(ctx, Song{Track: real.ID}, false, []string{library.KindFeiniu})
	must(err)
	if len(results) != 1 || results[0].Status != "changed" {
		t.Fatalf("unexpected write result: %+v", results)
	}
	if len(srv.deleted) != 2 || srv.deleted[0] != "g1" || srv.deleted[1] != "g41" {
		t.Fatalf("expected deduped deletes [g1 g41], got %v", srv.deleted)
	}
}

func TestFeiniuUnfavoritedCutTargetSkipsRemoteFavoriteRead(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	srv := &feiniuFavStub{playlistLibrary: playlistLibrary{kind: library.KindFeiniu}}
	s.Lib.Servers, s.Lib.CueCache = []library.Server{srv}, fileCache{}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(s.St.SetSetting(ctx, library.SettingOrder, library.KindFeiniu))

	rows := []store.TrackRow{
		{Path: "fn:file:hanlu", StreamGUID: "g1", Title: "寒露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "溪谷/寒露.flac", DurationMS: 210000},
		{Path: "fn:g41", GUID: "g41", Title: "白露", Artist: "青岚", Tagged: true, Format: "flac", FilePath: "溪谷/白露.flac", DurationMS: 200000},
	}
	file := store.FeiniuCueFile{
		Key:      "hdr-hanlu",
		Single:   "g1",
		SongPath: rows[0].Path,
		Meta:     audio.Meta{Duration: 210 * time.Second},
		Tracks: []store.FeiniuCueTrack{
			{GUID: "g1", Target: "fn:g41", Title: "白露", DurationMS: 200000, TrackNo: 1},
			{GUID: "g2", Target: "fn:cut:shuangjiang", Title: "霜降", DurationMS: 240000, TrackNo: 2},
		},
	}
	must(s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{
		Files: map[string]store.FeiniuCueFile{rows[0].FilePath: file},
	}, rows, nil))
	must(s.Lib.Load(ctx))

	real, ok := s.Lib.ByPath("fn:g41")
	if !ok {
		t.Fatal("missing target track")
	}
	if on, err := s.IsFavorite(ctx, Song{Track: real.ID}); err != nil || on {
		t.Fatalf("expected unfavorited: on=%v err=%v", on, err)
	}
	if locs := s.FavoriteLocations(ctx, Song{Track: real.ID}); len(locs) != 0 {
		t.Fatalf("expected no favorite locations, got %+v", locs)
	}
	if srv.favReads != 0 {
		t.Fatalf("expected zero remote Favorites calls for unfavorited track, got %d", srv.favReads)
	}
}
