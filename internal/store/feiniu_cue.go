package store

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"strconv"

	"trackferry/internal/audio"
)

// FeiniuCueFile shares cue_assets with folder scans in a separate account
// namespace. Only confirmed singles have list references. No frame data.
type FeiniuCueFile struct {
	Key    string
	Meta   audio.Meta
	Single string           `json:",omitempty"`
	Tracks []FeiniuCueTrack `json:",omitempty"`
}

type FeiniuCueTrack struct {
	GUID, Title string
	DurationMS  int64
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

// Switch the file identity and its selected song together. A changed GUID
// for the same file keeps its numeric ID and local playlist references.
func (s *Store) SaveFeiniuCues(ctx context.Context, scanID int64, scope string, files map[string]FeiniuCueFile, moves map[string]string, tracks []TrackRow, discarded []int64) error {
	if len(files)+len(tracks)+len(discarded) == 0 {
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
	for from, to := range moves {
		if _, err = tx.ExecContext(ctx, "UPDATE tracks SET path=? WHERE path=?", to, from); err != nil {
			return err
		}
		if _, err = tx.ExecContext(ctx, "UPDATE list_items SET ref=? WHERE ref=?", "lib:"+to, "lib:"+from); err != nil {
			return err
		}
	}
	if err = saveTracks(ctx, tx, scanID, tracks, nil, nil); err != nil {
		return err
	}
	for path, f := range files {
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
