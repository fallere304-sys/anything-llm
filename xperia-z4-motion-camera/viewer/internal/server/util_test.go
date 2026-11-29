package server

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"strconv"
)

type context_cancel = context.CancelFunc

func ctxCancel() (context.Context, context.CancelFunc) {
	return context.WithCancel(context.Background())
}
func b64(s string) string                 { return base64.StdEncoding.EncodeToString([]byte(s)) }
func jsonUnmarshal(b []byte, v any) error { return json.Unmarshal(b, v) }

func itoa(n int64) string { return strconv.FormatInt(n, 10) }
