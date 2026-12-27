package library

import (
	"cmp"
	"context"
	"path"
	"slices"
	"strings"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/store"
)

type cueHeaderReader interface {
	CueHeader(context.Context, string, string, int64) (audio.Meta, bool)
}

// A pregap or an unknown final duration only lowers the sum. Give every
// listed cut room to have been rounded to the nearest second.
func cueFile(ctx context.Context, reader cueHeaderReader, group []*Row, old store.FeiniuCueFile) store.FeiniuCueFile {
	if len(group) < 2 || reader == nil {
		return store.FeiniuCueFile{}
	}
	slices.SortFunc(group, func(a, b *Row) int {
		return cmp.Or(cmp.Compare(a.Track.TrackNo, b.Track.TrackNo), strings.Compare(a.GUID, b.GUID))
	})
	first, second := group[0].Track, group[1].Track
	src := first.Cue.Source
	if first.TrackNo <= 0 || second.TrackNo != first.TrackNo+1 || src.Size <= 0 {
		return store.FeiniuCueFile{}
	}
	var listed, tolerance int64
	for i, row := range group {
		if ms := row.Track.DurationMS; ms > 0 {
			listed += ms
			tolerance += 500
		}
		if row.cueKey == "" || row.Track.Cue.Source.Size != src.Size || i > 0 && row.Track.TrackNo == group[i-1].Track.TrackNo {
			return store.FeiniuCueFile{}
		}
	}
	if listed == 0 {
		return store.FeiniuCueFile{}
	}
	// The MP3 reader can only estimate the length of some variable-rate files.
	switch src.Format {
	case "flac", "wav", "m4a", "alac":
	default:
		return store.FeiniuCueFile{}
	}
	file := store.FeiniuCueFile{Key: group[0].cueKey, Meta: old.Meta}
	if file.Key != old.Key {
		m, ok := reader.CueHeader(ctx, first.GUID, src.Format, src.Size)
		if !ok || m.Duration <= 0 {
			return store.FeiniuCueFile{}
		}
		file.Meta = m
	}
	if file.Meta.Duration.Milliseconds()+tolerance >= listed {
		return file
	}
	file.Single = first.GUID
	for _, r := range group[1:] {
		t := r.Track
		file.Tracks = append(file.Tracks, store.FeiniuCueTrack{GUID: t.GUID, Title: t.Title, DurationMS: t.DurationMS})
	}
	return file
}

func originalSong(t store.TrackRow, m audio.Meta) store.TrackRow {
	src := t.Cue.Source
	t.Cue = nil
	t.Format, t.Size, t.SampleRate, t.Bits = src.Format, src.Size, cmp.Or(m.SampleRate, src.Rate), cmp.Or(m.Bits, src.Bits)
	t.DurationMS = m.Duration.Round(time.Millisecond).Milliseconds()
	if m.Album == "" || m.Album != t.Album {
		t.AlbumID = ""
	}
	title, artist := audio.FromName(t.FilePath)
	t.Title, t.Artist, t.Album = cmp.Or(m.Title, title, path.Base(t.FilePath)), cmp.Or(m.Artist, artist), m.Album
	t.Tagged, t.TrackNo, t.DiscNo = m.Title != "", m.TrackNo, m.DiscNo
	return t
}

// Discard virtual tracks only after counting them towards pagination. Old
// rejection keys are then left for the normal end-of-scan cleanup.
func resolveCueFiles(ctx context.Context, srv Server, rows []Row, files map[string]store.FeiniuCueFile, known map[string]store.TrackRow, seen map[string]bool) (map[string]store.FeiniuCueFile, map[string]string) {
	if files == nil {
		return nil, nil
	}
	f, _ := srv.(Feiniu)
	reader, _ := f.FeiniuAPI.(cueHeaderReader)
	groups := map[string][]*Row{}
	for i := range rows {
		if p := rows[i].Track.FilePath; p != "" {
			groups[p] = append(groups[p], &rows[i])
		}
	}
	updates := map[string]store.FeiniuCueFile{}
	moves := map[string]string{}
	for p, group := range groups {
		old := files[p]
		delete(files, p)
		file := cueFile(ctx, reader, group, old)
		if file.Key != old.Key || file.Single != old.Single || !slices.Equal(file.Tracks, old.Tracks) {
			updates[p] = file
		}
		if file.Single == "" {
			continue
		}
		chosen := group[0]
		chosen.Track = originalSong(chosen.Track, file.Meta)
		prev := RemotePrefix + old.Single
		if old.Single != "" && old.Single != file.Single && known[prev].FilePath == p && chosen.Track.ID == 0 {
			if _, stillListed := seen[prev]; !stillListed {
				moves[prev] = chosen.Track.Path
				delete(known, prev)
			}
		}
		for _, row := range group[1:] {
			row.Track.Path = ""
		}
	}
	for p := range files {
		updates[p] = store.FeiniuCueFile{}
	}
	return updates, moves
}

// Only the remote list reader follows these references. They must never
// become alternative paths for opening the physical file.
func feiniuSingles(rows []store.TrackRow, files map[string]store.FeiniuCueFile) (map[string]string, map[string]string) {
	singles, refs := map[string]string{}, map[string]string{}
	type key struct{ dir, title string }
	candidates := map[key][]store.TrackRow{}
	for p, f := range files {
		for _, track := range f.Tracks {
			k := key{path.Dir(p), track.Title}
			candidates[k] = nil
		}
	}
	if len(candidates) == 0 {
		return nil, nil
	}
	for _, t := range rows {
		if t.Cue != nil || t.FilePath == "" || !strings.HasPrefix(t.Path, RemotePrefix) {
			continue
		}
		if file := files[t.FilePath]; file.Single == t.GUID && file.Meta.Duration.Round(time.Millisecond).Milliseconds() == t.DurationMS {
			singles[t.GUID] = file.Key
			continue
		}
		k := key{path.Dir(t.FilePath), t.Title}
		if _, needed := candidates[k]; needed && t.DurationMS > 0 {
			candidates[k] = append(candidates[k], t)
		}
	}
	for p, f := range files {
		if singles[f.Single] == "" {
			continue
		}
		for _, track := range f.Tracks {
			match := ""
			if track.DurationMS > 0 {
				for _, t := range candidates[key{path.Dir(p), track.Title}] {
					if d := t.DurationMS - track.DurationMS; d < -2000 || d > 2000 {
						continue
					}
					if match != "" {
						match = ""
						break
					}
					match = t.Path
				}
			}
			refs[RemotePrefix+track.GUID] = match
		}
	}
	return singles, refs
}

func (l *Library) IsFeiniuSingle(guid, key string) bool {
	x := l.index()
	k := x.feiniuSingles[guid]
	return k != "" && (key == "" || key == k) && l.CueCache != nil && l.CueCache.Scope() == x.feiniuScope
}

func (l *Library) OriginalOnly(rel string) bool {
	guid, ok := strings.CutPrefix(rel, RemotePrefix)
	return ok && l.IsFeiniuSingle(guid, "")
}

func (l *Library) FeiniuListRef(p string) (string, bool) {
	x := l.index()
	if target, ok := x.feiniuRefs[p]; ok {
		return target, true
	}
	return p, x.feiniuSingles[strings.TrimPrefix(p, RemotePrefix)] != ""
}
