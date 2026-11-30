package controls

import (
	"bytes"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"net/url"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestArtworkOnlyValidatedLocalCacheImagesWithBoundedEviction(t *testing.T) {
	root := t.TempDir()
	cache := &ArtCache{Roots: []string{root}, items: map[string]Art{}}
	imageFile := func(name string, w, h int) string {
		t.Helper()
		path := filepath.Join(root, name)
		var out bytes.Buffer
		im := image.NewRGBA(image.Rect(0, 0, w, h))
		im.Set(0, 0, color.RGBA{R: name[0], G: name[len(name)-5], A: 255})
		png.Encode(&out, im)
		os.WriteFile(path, out.Bytes(), 0600)
		return (&url.URL{Scheme: "file", Path: path}).String()
	}
	source := imageFile("fixture.png", 2, 2)
	id := cache.Load(source)
	if id == "" {
		t.Fatal("valid cache image missing")
	}
	art, ok := cache.Get(id)
	if !ok || art.Type != "image/png" || len(art.Data) == 0 {
		t.Fatal(art, ok)
	}
	for _, bad := range []string{"https://example.org/art.png", "http://127.0.0.1/private", "file:///etc/passwd", source + "?query=1", source + "#fragment", "file://other/tmp/image", "file://user@localhost/tmp/image"} {
		if cache.Load(bad) != "" {
			t.Fatal("unsafe source", bad)
		}
	}
	if cache.Load(imageFile("huge.png", 1025, 1)) != "" {
		t.Fatal("oversized dimensions")
	}
	path := filepath.Join(root, "bad.png")
	os.WriteFile(path, []byte("not an image"), 0600)
	if cache.Load("file://"+path) != "" {
		t.Fatal("invalid image")
	}
	path = filepath.Join(root, "oversized.png")
	os.WriteFile(path, make([]byte, MaxArtwork+1), 0600)
	if cache.Load("file://"+path) != "" {
		t.Fatal("oversized file")
	}
	for i := 0; i < 10; i++ {
		if cache.Load(imageFile(fmt.Sprintf("art-%02d.png", i), 2, 2)) == "" {
			t.Fatal("valid distinct artwork")
		}
		if len(cache.items) > 8 {
			t.Fatal("unbounded cache")
		}
	}
	cache.items[id] = Art{Data: []byte("expired"), At: time.Now().Add(-2 * time.Minute)}
	if _, ok = cache.Get(id); ok {
		t.Fatal("expired cache")
	}
}
