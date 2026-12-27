package lists

import (
	"context"
	"testing"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/library"
	"trackferry/internal/store"
)

type lentCache struct{ library.CueCache }

func (lentCache) Scope() string { return "fixture" }

// lentFeiniu has the first cut of a leftover sheet as its only favourite.
type lentFeiniu struct {
	playlistLibrary
	written []string
}

func (*lentFeiniu) Prefix() string { return library.RemotePrefix }
func (*lentFeiniu) Favorites(context.Context) ([]library.RemoteSong, error) {
	return []library.RemoteSong{{GUID: "g1", Title: "小径"}}, nil
}
func (f *lentFeiniu) Favorite(_ context.Context, guid string, _ bool) error {
	f.written = append(f.written, guid)
	return nil
}
func (f *lentFeiniu) PutInPlaylist(_ context.Context, _, guid string, _ bool) (bool, error) {
	f.written = append(f.written, guid)
	return true, nil
}

// A recovered song that is none of the cuts streams by the GUID of the first.
// Here it can be collected; in Feiniu that would collect the first cut.
func TestFeiniuLentGUID(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	srv := &lentFeiniu{playlistLibrary: playlistLibrary{kind: library.KindFeiniu}}
	s.Lib.Servers, s.Lib.CueCache = []library.Server{srv}, lentCache{}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(s.St.SetSetting(ctx, library.SettingOrder, library.KindFeiniu))
	rows := []store.TrackRow{
		{Path: "fn:g1", GUID: "g1", Title: "月落", Tagged: true, Format: "flac", FilePath: "霜桥/月落.flac", DurationMS: 310000},
		{Path: "fn:g41", GUID: "g41", Title: "小径", Tagged: true, Format: "flac", FilePath: "霜桥/小径.flac", DurationMS: 200000},
	}
	file := store.FeiniuCueFile{Key: "header", Single: "g1", Meta: audio.Meta{Duration: 310 * time.Second},
		Tracks: []store.FeiniuCueTrack{{GUID: "g1", Title: "小径", DurationMS: 200000}, {GUID: "g2", Title: "白桦", DurationMS: 240000}}}
	must(s.St.SaveFeiniuCues(ctx, 1, "fixture", store.FeiniuCueChanges{Files: map[string]store.FeiniuCueFile{rows[0].FilePath: file}}, rows, nil))
	must(s.Lib.Load(ctx))
	song, ok := s.Lib.ByPath("fn:g1")
	if !ok || !s.Lib.FeiniuLent(song.Path) {
		t.Fatal(song)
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
}
