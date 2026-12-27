package store

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"fmt"
	"strconv"

	"trackferry/internal/audio"
)

// FeiniuCueFile shares cue_assets with folder scans in a separate account
// namespace. Only confirmed singles have list references. No frame data.
type FeiniuCueFile struct {
	Key        string
	Meta       audio.Meta
	WAVChecked bool             `json:",omitempty"`
	Single     string           `json:",omitempty"`
	Tracks     []FeiniuCueTrack `json:",omitempty"`
}

type FeiniuCueTrack struct {
	GUID, Title string
	DurationMS  int64
	TrackNo     int
}

func (s *Store) FeiniuCueFiles(ctx context.Context, scope string) (map[string]FeiniuCueFile, error) {
	rows, err := s.rd.QueryContext(ctx, "SELECT path,description FROM cue_assets WHERE scope=?", "fn:"+scope)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	files := map[string]FeiniuCueFile{}
	for rows.Next() {
		var path string
		var data []byte
		var file FeiniuCueFile
		if err := rows.Scan(&path, &data); err != nil {
			return nil, err
		}
		if err := json.Unmarshal(data, &file); err != nil {
			return nil, err
		}
		files[path] = file
	}
	return files, rows.Err()
}

// FeiniuSongs visits the ordinary files already published by this scan without
// materializing a second library-sized snapshot.
func (s *Store) FeiniuSongs(ctx context.Context, visit func(TrackRow)) error {
	rows, err := s.rd.QueryContext(ctx, "SELECT "+trackCols+" WHERE path GLOB 'fn:*' AND guid<>'' AND cue=''")
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var t TrackRow
		if err := scanTrack(rows, &t); err != nil {
			return err
		}
		visit(t)
	}
	return rows.Err()
}

type FeiniuCueChanges struct {
	Files map[string]FeiniuCueFile
	Moves map[string]string
	Refs  map[string]FeiniuCueRef
}

type FeiniuCueRef struct {
	ID     int64 // previously indexed virtual track, if any
	Target TrackRow
}

func repairFeiniuRefs(ctx context.Context, tx *sql.Tx, refs map[string]FeiniuCueRef) error {
	if len(refs) == 0 {
		return nil
	}
	replace := make(map[string][]TrackRow, len(refs))
	for from, r := range refs {
		t := r.Target
		replace[from] = []TrackRow{t}
		if r.ID == 0 {
			continue
		}
		// A path rename retained the original number.
		if t.ID == 0 {
			t.ID = r.ID
		}
		if r.ID != t.ID {
			if _, err := tx.ExecContext(ctx, "UPDATE playlist_progress SET track_id=? WHERE track_id=?", t.ID, r.ID); err != nil {
				return err
			}
		}
		label := t.Title
		if t.Artist != "" {
			label += " - " + t.Artist
		}
		if _, err := tx.ExecContext(ctx, `UPDATE alarms SET source_label=?,
    source_ref=json_set(source_ref,'$.track_id',?,'$.title',?,'$.artist',?)
    WHERE source_kind='track' AND json_valid(source_ref) AND json_extract(source_ref,'$.track_id')=?`, label, t.ID, t.Title, t.Artist, r.ID); err != nil {
			return err
		}
	}
	return rewriteCueLists(ctx, tx, CueChange{Replace: replace})
}

// Switch the file identity and its selected song together. A changed GUID
// for the same file keeps its numeric ID and local playlist references.
func (s *Store) SaveFeiniuCues(ctx context.Context, scanID int64, scope string, changes FeiniuCueChanges, tracks []TrackRow, discarded []int64) error {
	if len(changes.Files)+len(tracks)+len(discarded) == 0 {
		return nil
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, id := range discarded {
		if _, err = tx.ExecContext(ctx, "DELETE FROM tracks WHERE id=?", id); err != nil {
			return err
		}
		if _, err = recordLibraryChangeTx(ctx, tx, EntityTrack, strconv.FormatInt(id, 10), ChangeDelete); err != nil {
			return err
		}
	}
	for from, to := range changes.Moves {
		if _, err = tx.ExecContext(ctx, "UPDATE tracks SET path=? WHERE path=?", to, from); err != nil {
			return err
		}
	}
	if err = saveTracks(ctx, tx, scanID, tracks, nil, nil); err != nil {
		return err
	}
	if err = repairFeiniuRefs(ctx, tx, changes.Refs); err != nil {
		return err
	}
	for path, f := range changes.Files {
		if f.Key == "" {
			if _, err = tx.ExecContext(ctx, "DELETE FROM cue_assets WHERE scope=? AND path=?", "fn:"+scope, path); err != nil {
				return err
			}
			continue
		}
		data, err := json.Marshal(f)
		if err != nil {
			return err
		}
		id := fmt.Sprintf("fn:%x", sha256.Sum256([]byte(scope+"\x00"+path)))
		if _, err = tx.ExecContext(ctx, "INSERT OR REPLACE INTO cue_assets(id,scope,path,fingerprint,description) VALUES(?,?,?,?,?)", id, "fn:"+scope, path, f.Key, data); err != nil {
			return err
		}
	}
	return tx.Commit()
}
