package controls

import (
	"bytes"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

const MaxArtwork = 512 * 1024

type Art struct {
	Data []byte
	Type string
	At   time.Time
}
type ArtCache struct {
	mu    sync.Mutex
	Roots []string
	items map[string]Art
}

func NewArtCache() *ArtCache {
	root, _ := os.UserCacheDir()
	return &ArtCache{Roots: []string{root}, items: map[string]Art{}}
}
func (a *ArtCache) Load(source string) string {
	u, e := url.Parse(source)
	if e != nil || u.Scheme != "file" || u.User != nil || (u.Host != "" && u.Host != "localhost") || u.RawQuery != "" || u.Fragment != "" || !filepath.IsAbs(u.Path) {
		return ""
	}
	path, e := filepath.EvalSymlinks(u.Path)
	if e != nil {
		return ""
	}
	allowed := false
	for _, root := range a.Roots {
		if root == "" {
			continue
		}
		r, e := filepath.EvalSymlinks(root)
		if e == nil && strings.HasPrefix(path, r+string(filepath.Separator)) {
			allowed = true
		}
	}
	if !allowed {
		return ""
	}
	f, e := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if e != nil {
		return ""
	}
	defer f.Close()
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() || st.Size() > MaxArtwork || st.Size() <= 0 {
		return ""
	}
	data, e := io.ReadAll(io.LimitReader(f, MaxArtwork+1))
	if e != nil || len(data) > MaxArtwork {
		return ""
	}
	id := opaque("a.", string(data))
	if _, ok := a.Get(id); ok {
		return id
	}
	config, format, e := image.DecodeConfig(bytes.NewReader(data))
	if e != nil || (format != "png" && format != "jpeg") || config.Width < 1 || config.Height < 1 || config.Width > 1024 || config.Height > 1024 {
		return ""
	}
	if _, _, e = image.Decode(bytes.NewReader(data)); e != nil {
		return ""
	}
	contentType := "image/" + format
	a.mu.Lock()
	defer a.mu.Unlock()
	for k, v := range a.items {
		if time.Since(v.At) > time.Minute {
			delete(a.items, k)
		}
	}
	if len(a.items) >= 8 {
		oldest := ""
		at := time.Now()
		for k, v := range a.items {
			if v.At.Before(at) {
				oldest = k
				at = v.At
			}
		}
		delete(a.items, oldest)
	}
	a.items[id] = Art{data, contentType, time.Now()}
	return id
}
func (a *ArtCache) Get(id string) (Art, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	v, ok := a.items[id]
	if time.Since(v.At) > time.Minute {
		delete(a.items, id)
		return Art{}, false
	}
	return v, ok
}
