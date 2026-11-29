// Package mp4 reads the duration of an MP4 file from its movie header (mvhd).
package mp4

import (
	"encoding/binary"
	"errors"
	"io"
	"os"
)

// DurationMs returns the duration in milliseconds, or an error for files without a readable moov/mvhd.
func DurationMs(path string) (int64, error) {
	f, err := os.Open(path)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return 0, err
	}
	pos, end := int64(0), st.Size()
	for pos+8 <= end {
		typ, size, hdr, err := box(f, pos, end)
		if err != nil {
			return 0, err
		}
		if typ == "moov" {
			return mvhd(f, pos+hdr, pos+size)
		}
		pos += size
	}
	return 0, errors.New("moov not found")
}

func box(f *os.File, pos, end int64) (typ string, size, hdr int64, err error) {
	var b [16]byte
	if _, err = f.ReadAt(b[:8], pos); err != nil {
		return
	}
	size, hdr = int64(binary.BigEndian.Uint32(b[:4])), 8
	typ = string(b[4:8])
	if size == 1 {
		if _, err = f.ReadAt(b[8:16], pos+8); err != nil {
			return
		}
		size, hdr = int64(binary.BigEndian.Uint64(b[8:16])), 16
	} else if size == 0 {
		size = end - pos
	}
	if size < hdr || pos+size > end {
		err = errors.New("bad box")
	}
	return
}

func mvhd(f *os.File, pos, end int64) (int64, error) {
	for pos+8 <= end {
		typ, size, hdr, err := box(f, pos, end)
		if err != nil {
			return 0, err
		}
		if typ == "mvhd" {
			buf := make([]byte, 32)
			n, err := f.ReadAt(buf, pos+hdr)
			if err != nil && !errors.Is(err, io.EOF) {
				return 0, err
			}
			buf = buf[:n]
			if len(buf) < 20 {
				return 0, errors.New("short mvhd")
			}
			var ts, dur uint64
			if buf[0] == 1 { // version 1: 64-bit times
				if len(buf) < 32 {
					return 0, errors.New("short mvhd")
				}
				ts = uint64(binary.BigEndian.Uint32(buf[20:24]))
				dur = binary.BigEndian.Uint64(buf[24:32])
			} else {
				ts = uint64(binary.BigEndian.Uint32(buf[12:16]))
				dur = uint64(binary.BigEndian.Uint32(buf[16:20]))
			}
			if ts == 0 {
				return 0, errors.New("zero timescale")
			}
			return int64(dur * 1000 / ts), nil
		}
		pos += size
	}
	return 0, errors.New("mvhd not found")
}
