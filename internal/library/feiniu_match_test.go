package library

import (
	"slices"
	"testing"

	"trackferry/internal/store"
)

func TestMatchCue(t *testing.T) {
	type cut = store.FeiniuCueTrack
	song := func(title string, no int, ms int64) *store.TrackRow {
		return &store.TrackRow{Title: title, Tagged: true, TrackNo: no, DurationMS: ms, FilePath: title}
	}
	for _, tc := range []struct {
		name  string
		cuts  []cut
		songs []*store.TrackRow // the first is the file under the sheet
		want  []int
	}{
		{"nearest length", []cut{{Title: "囧璺", DurationMS: 200000}, {Title: "猋曂", DurationMS: 200140}, {Title: "淼骉", DurationMS: 300000}, {Title: "焱叕", DurationMS: 250000}},
			[]*store.TrackRow{song("潮声", 2, 200005), song("小径", 1, 200155), song("白桦", 1, 300010), song("远山", 3, 250008)}, []int{0, 1, 2, 3}},
		{"too close to tell", []cut{{Title: "囧璺", DurationMS: 200000}, {Title: "猋曂", DurationMS: 200040}, {Title: "淼骉", DurationMS: 300000}, {Title: "焱叕", DurationMS: 250000}, {Title: "垚犇", DurationMS: 280000}},
			[]*store.TrackRow{song("潮声", 0, 200020), song("白桦", 0, 300010), song("远山", 0, 250008), song("小径", 0, 280004)}, []int{-1, -1, 1, 2, 3}},
		{"length alone in an unrelated folder", []cut{{Title: "囧璺", DurationMS: 200000}, {Title: "猋曂", DurationMS: 240000}},
			[]*store.TrackRow{song("潮声", 0, 200005), song("白桦", 5, 300000)}, []int{-1, -1}},
		{"number with a near length", []cut{{Title: "囧璺", TrackNo: 1, DurationMS: 200000}, {Title: "猋曂", TrackNo: 2, DurationMS: 240000}},
			[]*store.TrackRow{song("潮声", 1, 200005), song("白桦", 2, 241000)}, []int{0, -1}},
		{"readable titles differ", []cut{{Title: "潮声", TrackNo: 1, DurationMS: 200000}, {Title: "白桦", TrackNo: 2, DurationMS: 240000}, {Title: "远山", TrackNo: 3}},
			[]*store.TrackRow{song("潮声", 1, 200005), song("白桦 (Live)", 2, 240000), song("红叶", 3, 250000)}, []int{0, -1, -1}},
		// Encoding damage spares ASCII, so one English title proves nothing about the rest.
		{"ASCII title in a damaged sheet", []cut{{Title: "Intro", DurationMS: 60000}, {Title: "猋曂", DurationMS: 240000}, {Title: "Outro", DurationMS: 90000}},
			[]*store.TrackRow{song("Intro", 0, 60010), song("白桦", 0, 240010), song("Coda", 0, 90000)}, []int{0, 1, -1}},
		{"same title, known length first", []cut{{Title: "潮声", DurationMS: 200000}, {Title: "潮声"}},
			[]*store.TrackRow{song("潮声", 0, 200100)}, []int{0, -1}},
		{"a copy is not pushed on", []cut{{Title: "潮声", DurationMS: 200000}, {DurationMS: 200200}},
			[]*store.TrackRow{song("潮声", 0, 200000), song("白桦", 0, 200000)}, []int{0, -1}},
		{"last cut by number", []cut{{Title: "囧璺", TrackNo: 1, DurationMS: 200000}, {Title: "猋曂", TrackNo: 2}},
			[]*store.TrackRow{song("潮声", 2, 260000)}, []int{-1, 0}},
		{"last number of a stray file", []cut{{Title: "囧璺", TrackNo: 1, DurationMS: 200000}, {Title: "猋曂", TrackNo: 2}},
			[]*store.TrackRow{song("潮声", 0, 230000), song("白桦", 2, 260000)}, []int{-1, -1}},
		{"last number, numbers contradicted", []cut{{Title: "潮声", TrackNo: 1, DurationMS: 200000}, {TrackNo: 2, Title: ""}},
			[]*store.TrackRow{song("潮声", 7, 200000), song("白桦", 2, 260000)}, []int{0, -1}},
		{"last number of another disc", []cut{{Title: "潮声", TrackNo: 1, DiscNo: 1, DurationMS: 200000}, {TrackNo: 2, DiscNo: 1}},
			[]*store.TrackRow{song("潮声", 1, 200000), {Title: "白桦", Tagged: true, TrackNo: 2, DiscNo: 2, DurationMS: 260000}}, []int{0, -1}},
		{"last by number", []cut{{Title: "潮声", TrackNo: 1, DurationMS: 200000}, {TrackNo: 2}},
			[]*store.TrackRow{song("潮声", 1, 200000), song("白桦", 2, 260000)}, []int{0, 1}},
		{"file name for a title", []cut{{Title: "潮声", DurationMS: 200000}, {Title: "白桦", DurationMS: 240000}},
			[]*store.TrackRow{song("潮声", 0, 200000), {Title: "02. 白桦", FilePath: "a/02. 白桦.wav", DurationMS: 240000}}, []int{0, 1}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := matchCue(tc.songs[0].FilePath, tc.cuts, tc.songs); !slices.Equal(got, tc.want) {
				t.Fatalf("got %v, want %v", got, tc.want)
			}
		})
	}
}
