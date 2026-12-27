package library

import (
	"io/fs"
	"strings"
	"testing"

	"trackferry/internal/audio"
)

func TestLocalCueParkedAlbumKeepsIdentityAndDropsStaleTracks(t *testing.T) {
	t.Run("swap with older deleted copy keeps active album", func(t *testing.T) {
		d := newDiscs(t)
		d.album("旧备份", "晨星", 1)
		scan(t, d.l, 3)
		d.album("CD1", "晨星", 1)
		d.album("CD2", "山雨", 2)
		scan(t, d.l, 7)
		d.remove("旧备份")
		scan(t, d.l, 5)

		star := d.song("晨星")
		list := d.list("常听", star)

		d.move("CD1", "swap")
		d.move("CD2", "CD1")
		d.move("swap", "CD2")
		scan(t, d.l, 5)

		d.same("晨星", star, "CD2")
		if got := d.reaches(list); got != "晨星" {
			t.Fatalf("playlist lost active album after swap: got %q, want 晨星", got)
		}
	})

	t.Run("overwrite with unreadable sibling does not leave stale tracks or hijack list on collapse", func(t *testing.T) {
		d := newDiscs(t)
		d.album("华语/CD1", "晨星", 1)
		d.album("华语/CD3", "山雨", 2)
		put(t, d.dir, "华语/lock.mp3", id3("锁", "林原"))
		scan(t, d.l, 6)

		star := d.song("晨星")
		list := d.list("常听", star)

		// 用山雨的副本覆写华语/CD1，同时让同 root 下另一个文件读错以跳过 DropUnseen。
		d.album("华语/CD1", "山雨", 2)
		put(t, d.dir, "华语/lock.mp3", append(id3("锁", "林原"), 0))
		origRead := readAudioFile
		t.Cleanup(func() { readAudioFile = origRead })
		readAudioFile = func(p, ext string) (audio.Meta, error) {
			if strings.HasSuffix(p, "lock.mp3") {
				return audio.Meta{}, fs.ErrPermission
			}
			return origRead(p, ext)
		}
		d.must(d.l.Scan(t.Context()))

		if got, ok := d.l.Track(star.ID); ok {
			t.Fatalf("displaced track remained indexed after overwrite: %+v", got)
		}

		// 随后恢复读权限并移走华语/CD1 的 CUE 退回整轨，不应把晨星的歌单折叠到山雨整轨。
		readAudioFile = origRead
		d.remove("华语/CD1/disc.cue")
		d.must(d.l.Scan(t.Context()))
		if got := d.reaches(list); got != "-" {
			t.Fatalf("absent album playlist hijacked by replacement whole file: got %q, want -", got)
		}
		d.album("华语/CD2", "晨星", 1)
		d.must(d.l.Scan(t.Context()))
		d.same("晨星", star, "华语/CD2")
		if got := d.reaches(list); got != "晨星" {
			t.Fatal(got)
		}
	})
}
