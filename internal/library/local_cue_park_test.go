package library

import (
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"trackferry/internal/audio"
	"trackferry/internal/store"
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

	t.Run("interrupted swap with older deleted copy keeps parked album", func(t *testing.T) {
		d := newDiscs(t)
		d.album("旧备份", "云雀", 1)
		scan(t, d.l, 3)
		d.album("CD1", "云雀", 1)
		d.album("CD2", "松涛", 2)
		scan(t, d.l, 7)
		d.remove("旧备份")
		scan(t, d.l, 5)

		bird := d.song("云雀")
		list := d.list("夜听", bird)

		d.move("CD1", ".swap")
		d.move("CD2", "CD1")
		scan(t, d.l, 3)

		d.move(".swap", "CD2")
		scan(t, d.l, 5)

		d.same("云雀", bird, "CD2")
		if got := d.reaches(list); got != "云雀" {
			t.Fatalf("playlist lost parked album after interrupted swap: got %q", got)
		}
	})

	t.Run("multiple parked copies prefer latest parked then oldest", func(t *testing.T) {
		countParked := func(t *testing.T, d *discs, fp string) (parked int, scans map[int64]bool) {
			t.Helper()
			all, err := d.l.st.CueAssetsByAudio(t.Context(), d.l.ListRoot(), fp)
			d.must(err)
			scans = map[int64]bool{}
			for _, a := range all {
				if a.Path == "" {
					parked++
					scans[a.ParkedScan] = true
				}
			}
			return parked, scans
		}
		for _, oldFirst := range []bool{true, false} {
			name := "active created first"
			if oldFirst {
				name = "old copy created first"
			}
			t.Run(name, func(t *testing.T) {
				d := newDiscs(t)
				if oldFirst {
					d.album("旧备份", "云雀", 1)
					scan(t, d.l, 3)
					d.album("CD1", "云雀", 1)
					d.album("CD2", "松涛", 2)
					d.album("CD3", "寒梅", 3)
					scan(t, d.l, 9)
				} else {
					d.album("CD1", "云雀", 1)
					d.album("CD2", "松涛", 2)
					d.album("CD3", "寒梅", 3)
					scan(t, d.l, 7)
					d.album("旧备份", "云雀", 1)
					scan(t, d.l, 9)
				}
				var bird store.TrackRow
				for _, r := range d.l.AllTracks() {
					if r.Title == "云雀" && r.Cue != nil && r.Cue.Local.Path == "CD1/disc.wav" {
						bird = r
					}
				}
				if bird.ID == 0 {
					t.Fatal("missing CD1 track")
				}
				asset, err := d.l.st.CueAsset(t.Context(), d.l.ListRoot(), "CD1/disc.wav")
				d.must(err)
				list := d.list("常听", bird)

				// 旧备份先在早一轮被已知专辑 CD3 覆写停放且一直未归位。
				d.remove("旧备份")
				d.move("CD3", "旧备份")
				scan(t, d.l, 7)

				// 之后活跃的 CD1 在换碟中断时被已知专辑 CD2 覆写停放。
				d.move("CD1", ".swap")
				d.move("CD2", "CD1")
				scan(t, d.l, 5)

				if parked, scans := countParked(t, d, asset.Fingerprint); parked != 2 || len(scans) != 2 {
					t.Fatalf("expected 2 parked copies from distinct scans, got parked=%d scans=%v", parked, scans)
				}

				// 下一轮归位应认回最近停放的活跃盘，而不是更早停放的旧备份。
				d.move(".swap", "CD2")
				scan(t, d.l, 7)

				d.same("云雀", bird, "CD2")
				if got := d.reaches(list); got != "云雀" {
					t.Fatalf("playlist lost latest parked album: got %q", got)
				}
			})
		}

		t.Run("same scan parked falls back to oldest", func(t *testing.T) {
			d := newDiscs(t)
			d.album("原盘", "云雀", 1)
			scan(t, d.l, 3)
			orig := d.song("云雀")
			asset, err := d.l.st.CueAsset(t.Context(), d.l.ListRoot(), "原盘/disc.wav")
			d.must(err)
			list := d.list("原单", orig)
			d.album("副本", "云雀", 1)
			d.album("CD2", "松涛", 2)
			d.album("CD3", "寒梅", 3)
			scan(t, d.l, 9)

			// 同轮被已知专辑覆写停放，下一轮只放回一张时认回更早创建的原盘。
			d.remove("原盘")
			d.remove("副本")
			d.move("CD2", "原盘")
			d.move("CD3", "副本")
			scan(t, d.l, 5)
			if parked, scans := countParked(t, d, asset.Fingerprint); parked != 2 || len(scans) != 1 {
				t.Fatalf("expected 2 parked copies from same scan, got parked=%d scans=%v", parked, scans)
			}

			d.album("归档", "云雀", 1)
			scan(t, d.l, 7)

			d.same("云雀", orig, "归档")
			if got := d.reaches(list); got != "云雀" {
				t.Fatalf("playlist lost original album when parked in same scan: got %q", got)
			}
		})
	})

	t.Run("three disc rotation keeps all identities", func(t *testing.T) {
		for _, reverse := range []bool{false, true} {
			d := newDiscs(t)
			d.album("CD1", "晨星", 1)
			d.album("CD2", "山雨", 2)
			d.album("CD3", "松涛", 3)
			scan(t, d.l, 7)
			star, rain, pine := d.song("晨星"), d.song("山雨"), d.song("松涛")
			list := d.list("轮播", star, rain, pine)

			if !reverse {
				d.move("CD1", ".swap")
				d.move("CD3", "CD1")
				d.move("CD2", "CD3")
				d.move(".swap", "CD2")
				scan(t, d.l, 7)
				d.same("晨星", star, "CD2")
				d.same("山雨", rain, "CD3")
				d.same("松涛", pine, "CD1")
			} else {
				d.move("CD1", ".swap")
				d.move("CD2", "CD1")
				d.move("CD3", "CD2")
				d.move(".swap", "CD3")
				scan(t, d.l, 7)
				d.same("晨星", star, "CD3")
				d.same("山雨", rain, "CD1")
				d.same("松涛", pine, "CD2")
			}
			if got := d.reaches(list); got != "晨星 山雨 松涛" {
				t.Fatalf("rotation reverse=%v: got %q", reverse, got)
			}
		}
	})

	t.Run("overwrite without sheet drops stale tracks and parks old album when unreadable", func(t *testing.T) {
		d := newDiscs(t)
		d.album("民谣/CD1", "云雀", 1)
		put(t, d.dir, "民谣/lock.mp3", id3("锁", "青松"))
		scan(t, d.l, 4)

		bird := d.song("云雀")
		list := d.list("夜听", bird)

		d.remove("民谣/CD1/disc.cue")
		d.whole("民谣/CD1", 2)
		put(t, d.dir, "民谣/lock.mp3", append(id3("锁", "青松"), 0))
		origRead := readAudioFile
		t.Cleanup(func() { readAudioFile = origRead })
		readAudioFile = func(p, ext string) (audio.Meta, error) {
			if strings.HasSuffix(p, "lock.mp3") {
				return audio.Meta{}, fs.ErrPermission
			}
			return origRead(p, ext)
		}
		d.must(d.l.Scan(t.Context()))

		if got, ok := d.l.Track(bird.ID); ok {
			t.Fatalf("stale virtual cut remained indexed after non-CUE overwrite: %+v", got)
		}

		readAudioFile = origRead
		d.album("民谣/CD2", "云雀", 1)
		d.must(d.l.Scan(t.Context()))
		d.same("云雀", bird, "民谣/CD2")
		if got := d.reaches(list); got != "云雀" {
			t.Fatalf("parked album lost playlist after non-CUE overwrite: got %q", got)
		}
	})
}

func TestLocalCueVacatedReadErrorDefersWithoutDuplicate(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root bypasses chmod 0000")
	}

	t.Run("swap deferred while other album unreadable", func(t *testing.T) {
		d := newDiscs(t)
		d.album("CD1", "云雀", 1)
		d.album("CD2", "松涛", 2)
		scan(t, d.l, 5)
		bird, pine := d.song("云雀"), d.song("松涛")
		list := d.list("常听", bird, pine)

		d.move("CD1", ".swap")
		d.move("CD2", "CD1")
		d.move(".swap", "CD2")

		locked := filepath.Join(d.dir, "CD2", "disc.wav")
		d.must(os.Chmod(locked, 0o000))
		t.Cleanup(func() { _ = os.Chmod(locked, 0o644) })

		// CD2 读错时本轮不新建身份，也不误删任何一张盘的分轨。
		d.must(d.l.Scan(t.Context()))
		if d.l.Size() != 5 {
			t.Fatalf("unexpected track count during unreadable swap: %d", d.l.Size())
		}
		d.same("云雀", bird, "CD1")
		d.same("松涛", pine, "CD2")

		// 恢复权限后下一轮正常完成互换，原身份与歌单全部保住。
		d.must(os.Chmod(locked, 0o644))
		scan(t, d.l, 5)
		d.same("云雀", bird, "CD2")
		d.same("松涛", pine, "CD1")
		if got := d.reaches(list); got != "云雀 松涛" {
			t.Fatalf("playlist after deferred swap: got %q", got)
		}
	})

	t.Run("new folder deferred without plain fallback while source unreadable", func(t *testing.T) {
		d := newDiscs(t)
		d.album("CD2", "松涛", 2)
		scan(t, d.l, 3)
		pine := d.song("松涛")
		list := d.list("常听", pine)

		d.album("CD3", "松涛", 2)
		locked := filepath.Join(d.dir, "CD2", "disc.wav")
		d.must(os.Chmod(locked, 0o000))
		t.Cleanup(func() { _ = os.Chmod(locked, 0o644) })

		d.must(d.l.Scan(t.Context()))
		if _, leaked := d.l.ByPath("CD3/disc.wav"); leaked {
			t.Fatal("deferred CUE album leaked as plain whole file")
		}
		if d.l.Size() != 3 {
			t.Fatalf("expected original 3 tracks while source unreadable, got %d", d.l.Size())
		}

		// 权限恢复且旧目录移除后，CD3 正常认回松涛原身份。
		d.must(os.Chmod(locked, 0o644))
		d.remove("CD2")
		scan(t, d.l, 3)
		d.same("松涛", pine, "CD3")
		if got := d.reaches(list); got != "松涛" {
			t.Fatalf("playlist after deferred move: got %q", got)
		}
	})
}
