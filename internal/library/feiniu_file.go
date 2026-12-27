package library

import (
	"cmp"
	"context"
	"path"
	"slices"
	"strings"
	"time"

	"trackferry/internal/audio"
	"trackferry/internal/names"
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
	if first.Cue == nil {
		return store.FeiniuCueFile{}
	}
	src := first.Cue.Source
	if first.TrackNo <= 0 || second.TrackNo != first.TrackNo+1 || src.Size <= 0 {
		return store.FeiniuCueFile{}
	}
	var listed, tolerance int64
	for i, row := range group {
		if row.Track.Cue == nil {
			return store.FeiniuCueFile{}
		}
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
	probe := group[0]
	for _, r := range group {
		if r.GUID == old.Single {
			probe = r
			break
		}
	}
	file := store.FeiniuCueFile{Key: probe.cueKey, Meta: old.Meta, WAVChecked: src.Format == "wav"}
	if file.Key != old.Key || file.WAVChecked != old.WAVChecked {
		m, ok := reader.CueHeader(ctx, probe.GUID, src.Format, src.Size)
		if !ok || m.Duration <= 0 {
			return store.FeiniuCueFile{}
		}
		file.Meta = m
	}
	if file.Meta.Duration.Milliseconds()+tolerance >= listed {
		return file
	}
	file.Single = first.GUID
	return file
}

func originalSong(t store.TrackRow, m audio.Meta, neighbours []store.TrackRow) store.TrackRow {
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
	// Rejoin a real album only when its name has one ID in this directory.
	if m.Album != "" {
		var id string
		for _, t := range neighbours {
			if t.Album != m.Album || t.AlbumID == "" {
				continue
			}
			if id != "" && id != t.AlbumID {
				id = ""
				break
			}
			id = t.AlbumID
		}
		if id != "" {
			t.AlbumID = id
		}
	}
	return t
}

// A residual sheet has no trustworthy start offsets. Prefer a tagged title,
// then a track number. A duration alone is useful only for one unclaimed cut.
func chooseSingle(group []*Row, m audio.Meta, neighbours []store.TrackRow) int {
	title := names.Norm(m.Title)
	var titles, lengths []int
	number := -1
	for i, r := range group {
		t := r.Track
		if m.TrackNo > 0 && t.TrackNo == m.TrackNo {
			number = i
		}
		if !nearDuration(t.DurationMS, m.Duration.Milliseconds()) {
			continue
		}
		if title != "" && title == names.Norm(t.Title) {
			titles = append(titles, i)
		}
		lengths = append(lengths, i)
	}
	if len(titles) == 1 {
		return titles[0]
	}
	if number >= 0 {
		return number
	}
	if len(lengths) == 1 && lengths[0] != 0 && len(neighbours) > 0 {
		i := lengths[0]
		// A different file in this directory can already account for this length.
		for _, t := range neighbours {
			if nearDuration(group[i].Track.DurationMS, t.DurationMS) {
				return 0
			}
		}
		// Require some independent evidence that these files belong to
		// this sheet, rather than just a similar length in an unrelated folder.
		for _, r := range group {
			t := r.Track
			if cueSibling(store.FeiniuCueTrack{TrackNo: t.TrackNo, Title: t.Title, DurationMS: t.DurationMS}, neighbours, "").Path != "" {
				return i
			}
		}
	}
	return 0
}

func nearDuration(a, b int64) bool { return a > 0 && b > 0 && a-b >= -2000 && a-b <= 2000 }

// Resolve references only within the same directory. An ambiguous match is
// missing, never permission to play the old virtual GUID as an original.
func cueSibling(track store.FeiniuCueTrack, candidates []store.TrackRow, exclude string) store.TrackRow {
	title := names.Norm(track.Title)
	var match store.TrackRow
	best := 0
	for _, t := range candidates {
		if t.FilePath == exclude || !nearDuration(track.DurationMS, t.DurationMS) {
			continue
		}
		score := 0
		if title != "" && title == names.Norm(t.Title) {
			score += 2
		}
		if track.TrackNo > 0 && track.TrackNo == t.TrackNo {
			score++
		}
		if score > best {
			match, best = t, score
		} else if score == best {
			match = store.TrackRow{}
		}
	}
	return match
}

// Discard virtual tracks only after counting them towards pagination. Old
// rejection keys are then left for the normal end-of-scan cleanup.
func (l *Library) resolveCueFiles(ctx context.Context, srv Server, rows []Row, files map[string]store.FeiniuCueFile, known map[string]store.TrackRow, seen map[string]bool, added bool) (store.FeiniuCueChanges, error) {
	var change store.FeiniuCueChanges
	f, _ := srv.(Feiniu)
	reader, _ := f.FeiniuAPI.(cueHeaderReader)
	groups := map[string][]*Row{}
	for i := range rows {
		if p := rows[i].Track.FilePath; p != "" {
			groups[p] = append(groups[p], &rows[i])
		}
	}
	// Only retain neighbours for confirmed singles. Ordinary songs have already
	// been saved by page, and need no extra work in a library without remnants.
	resolved := map[string]store.FeiniuCueFile{}
	dirs := map[string][]store.TrackRow{}
	for p, group := range groups {
		file := cueFile(ctx, reader, group, files[p])
		resolved[p] = file
		if file.Single != "" {
			dirs[path.Dir(p)] = nil
		}
	}
	if len(dirs) > 0 {
		add := func(t store.TrackRow) {
			if t.Cue != nil || t.FilePath == "" || groups[t.FilePath] != nil {
				return
			}
			if _, ok := seen[t.Path]; !ok {
				return
			}
			dir := path.Dir(t.FilePath)
			if _, ok := dirs[dir]; ok {
				dirs[dir] = append(dirs[dir], t)
			}
		}
		if added {
			if err := l.st.FeiniuSongs(ctx, add); err != nil {
				return change, err
			}
		} else {
			for _, t := range known {
				add(t)
			}
		}
	}
	change.Files = map[string]store.FeiniuCueFile{}
	change.Moves = map[string]string{}
	change.Refs = map[string]store.FeiniuCueRef{}
	for p, group := range groups {
		old := files[p]
		delete(files, p)
		file := resolved[p]
		neighbours := dirs[path.Dir(p)]
		chosen := group[0]
		if file.Single != "" {
			i := chooseSingle(group, file.Meta, neighbours)
			chosen = group[i]
			file.Single, file.Key = chosen.GUID, chosen.cueKey
			chosen.Track = originalSong(chosen.Track, file.Meta, neighbours)
			for _, r := range group {
				if r == chosen {
					continue
				}
				t := r.Track
				file.Tracks = append(file.Tracks, store.FeiniuCueTrack{GUID: t.GUID, Title: t.Title, DurationMS: t.DurationMS, TrackNo: t.TrackNo})
				r.Track.Path = ""
			}
		}
		changed := file.Key != old.Key || file.WAVChecked != old.WAVChecked || file.Single != old.Single || !slices.Equal(file.Tracks, old.Tracks)
		if changed {
			change.Files[p] = file
		}
		if file.Single == "" && (len(group) != 1 || chosen.Track.Cue != nil) {
			continue
		}
		prev := RemotePrefix + old.Single
		to := chosen.Track
		if old.Single != "" && prev != to.Path && known[prev].FilePath == p && to.ID == 0 {
			_, listed := seen[prev]
			if !listed || slices.ContainsFunc(group, func(r *Row) bool { return r.GUID == old.Single }) {
				change.Moves[prev] = to.Path
				change.Refs[prev] = store.FeiniuCueRef{ID: known[prev].ID, Target: to}
				delete(known, prev)
			}
		}
		if file.Single == "" || !changed {
			continue
		}
		// 1.32 may already have indexed the wrong cuts. The chosen GUID keeps
		// its number, while each displaced cut can point to a different file.
		change.Refs[to.Path] = store.FeiniuCueRef{ID: to.ID, Target: to}
		for _, track := range file.Tracks {
			from := RemotePrefix + track.GUID
			if change.Moves[from] != "" {
				continue
			}
			if sibling := cueSibling(track, neighbours, ""); sibling.Path != "" {
				change.Refs[from] = store.FeiniuCueRef{ID: known[from].ID, Target: sibling}
			}
		}
	}
	for p := range files {
		change.Files[p] = store.FeiniuCueFile{}
	}
	return change, nil
}

func feiniuSingles(rows []store.TrackRow, files map[string]store.FeiniuCueFile) (map[string]string, map[string]string) {
	dirs := map[string][]store.TrackRow{}
	for p, f := range files {
		if f.Single != "" {
			dirs[path.Dir(p)] = nil
		}
	}
	if len(dirs) == 0 {
		return nil, nil
	}
	singles, refs := map[string]string{}, map[string]string{}
	for _, t := range rows {
		if t.Cue != nil || t.FilePath == "" || !strings.HasPrefix(t.Path, RemotePrefix) {
			continue
		}
		if file := files[t.FilePath]; file.Single == t.GUID && file.Meta.Duration.Round(time.Millisecond).Milliseconds() == t.DurationMS {
			// Before the first rescan, never grant a WAV exception based on the
			// old tag reader, which accepted truncated data and DTS-CD headers.
			if t.Format == "wav" && !file.WAVChecked {
				refs[t.Path] = ""
				for _, cut := range file.Tracks {
					refs[RemotePrefix+cut.GUID] = ""
				}
				continue
			}
			singles[t.GUID] = file.Key
		}
		dir := path.Dir(t.FilePath)
		if _, ok := dirs[dir]; ok {
			dirs[dir] = append(dirs[dir], t)
		}
	}
	for p, f := range files {
		if singles[f.Single] == "" {
			continue
		}
		for _, track := range f.Tracks {
			refs[RemotePrefix+track.GUID] = cueSibling(track, dirs[path.Dir(p)], p).Path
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
	if !strings.HasPrefix(p, RemotePrefix) {
		return p, false
	}
	x := l.index()
	if target, ok := x.feiniuRefs[p]; ok {
		return target, true
	}
	return p, x.feiniuSingles[strings.TrimPrefix(p, RemotePrefix)] != ""
}
