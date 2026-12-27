package library

import (
	"unicode"

	"trackferry/internal/audio"
	"trackferry/internal/names"
	"trackferry/internal/store"
)

const (
	cueLengthGap   = 2000 // a cut and its file never differ by more
	cueLengthNear  = 250  // close enough for a length to name the song at all
	cueLengthExact = 50   // what splitting an album usually leaves
)

// matchCue pairs the cuts of a leftover sheet with the songs of its directory, at
// most one to one; -1 is a cut without a certain song. own is the file under the
// sheet. In order of trust:
//  1. the same title and about the same length;
//  2. a length nearer than any other, when the track number agrees or the rest of
//     the sheet fits this directory;
//  3. for a cut of unknown length, a track number no other pair speaks against.
//
// Titles of a readable sheet that differ rule a pair out. A missing song is only
// missing, while a wrong one replaces what somebody chose.
func matchCue(own string, tracks []store.FeiniuCueTrack, songs []*store.TrackRow) []int {
	match := make([]int, len(tracks))
	taken := make([]bool, len(songs))
	cuts, titles := make([]string, len(tracks)), make([]string, len(songs))
	for i, t := range tracks {
		match[i], cuts[i] = -1, names.Norm(t.Title)
	}
	for j, s := range songs {
		title := s.Title
		if !s.Tagged {
			title, _ = audio.FromName(s.FilePath)
		}
		titles[j] = names.Norm(title)
	}
	// A sheet in the wrong encoding reads as ordinary characters, and only its
	// ASCII titles survive. One title found here vouches for others of its kind.
	var plain, wide bool
	for _, c := range cuts {
		for _, s := range titles {
			if c != "" && c == s {
				plain = true
				wide = wide || !ascii(c)
			}
		}
	}
	conflict := func(i, j int) bool {
		return cuts[i] != "" && titles[j] != "" && cuts[i] != titles[j] && (wide || plain && ascii(cuts[i]))
	}
	gap := func(i, j int) int64 {
		if songs[j].DurationMS <= 0 {
			return -1
		}
		if tracks[i].DurationMS <= 0 {
			return cueLengthGap
		}
		d := max(tracks[i].DurationMS-songs[j].DurationMS, songs[j].DurationMS-tracks[i].DurationMS)
		if d > cueLengthGap {
			return -1
		}
		return d
	}
	numbered := func(i, j int) bool {
		t, s := tracks[i], songs[j]
		return t.TrackNo > 0 && t.TrackNo == s.TrackNo && (t.DiscNo <= 0 || s.DiscNo <= 0 || t.DiscNo == s.DiscNo)
	}
	fits := 0
	for _, p := range nearest(len(tracks), len(songs), func(i, j int) int64 {
		if cuts[i] == "" || cuts[i] != titles[j] {
			return -1
		}
		return gap(i, j)
	}) {
		match[p.cut], taken[p.song] = p.song, true
		fits = 3
	}
	// Songs already placed still compete, so that a second copy is not pushed on
	// to the next best cut.
	lengths := nearest(len(tracks), len(songs), func(i, j int) int64 {
		if tracks[i].DurationMS <= 0 || conflict(i, j) {
			return -1
		}
		return gap(i, j)
	})
	for _, p := range lengths {
		if p.gap <= cueLengthExact {
			fits++
		}
	}
	for _, p := range lengths {
		others := fits
		if p.gap <= cueLengthExact {
			others--
		}
		if p.gap <= cueLengthNear && match[p.cut] < 0 && !taken[p.song] && (others >= 2 || numbered(p.cut, p.song)) {
			match[p.cut], taken[p.song] = p.song, true
		}
	}
	// Track numbers can be wrong, or those of another disc.
	holders := map[int]int{}
	for _, s := range songs {
		if s.TrackNo > 0 {
			holders[s.TrackNo]++
			if holders[s.TrackNo] > 1 {
				return match
			}
		}
	}
	for i, j := range match {
		if j >= 0 && tracks[i].TrackNo > 0 && songs[j].TrackNo > 0 && !numbered(i, j) {
			return match
		}
	}
	for i := range tracks {
		for j, s := range songs {
			if tracks[i].DurationMS > 0 || match[i] >= 0 || taken[j] || s.DurationMS <= 0 || !numbered(i, j) || conflict(i, j) || fits < 2 && s.FilePath != own {
				continue
			}
			near := false
			for k := range tracks {
				d := gap(k, j)
				near = near || tracks[k].DurationMS > 0 && !conflict(k, j) && d >= 0 && d <= cueLengthNear
			}
			if !near {
				match[i], taken[j] = j, true
			}
		}
	}
	return match
}

type cuePair struct {
	cut, song int
	gap       int64
}

// nearest gives the pairs in which each is clearly the closest to the other.
// gap < 0 rules a pair out.
func nearest(cuts, songs int, gap func(i, j int) int64) []cuePair {
	clearly := func(n int, gap func(int) int64) (int, int64) {
		at, best, next := -1, int64(0), int64(-1)
		for k := range n {
			d := gap(k)
			switch {
			case d < 0:
			case at < 0:
				at, best = k, d
			case d < best:
				at, best, next = k, d, best
			case next < 0 || d < next:
				next = d
			}
		}
		if next >= 0 && next <= 2*best+cueLengthExact {
			return -1, 0
		}
		return at, best
	}
	var out []cuePair
	for i := range cuts {
		j, d := clearly(songs, func(j int) int64 { return gap(i, j) })
		if j < 0 {
			continue
		}
		if back, _ := clearly(cuts, func(i int) int64 { return gap(i, j) }); back == i {
			out = append(out, cuePair{i, j, d})
		}
	}
	return out
}

func ascii(s string) bool {
	for _, r := range s {
		if r > unicode.MaxASCII {
			return false
		}
	}
	return true
}
