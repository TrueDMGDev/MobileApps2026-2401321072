package protocol

import (
	"strings"
	"testing"
)

func TestStrictControlAndPublicOrigins(t *testing.T) {
	o := Open{1, "open", Random(16), Random(32), 1}
	if o.Validate() != nil {
		t.Fatal("valid open")
	}
	o.Type = "client"
	if o.Validate() == nil {
		t.Fatal("wrong role")
	}
	for _, u := range []string{"http://x/", "https://user:pass@x/", "https://x/path", "https://x/?x=1", "https://x/#f"} {
		if PublicURL(u) == nil {
			t.Fatal(u)
		}
	}
	if PublicURL("https://relay.example/") != nil {
		t.Fatal("origin")
	}
	for _, b := range []string{`{"version":1,"version":2}`, `{"version":"1"}`, `{"extra":1}`, `{} {}`, `{"token":{"x":1,"x":2}}`} {
		var q Open
		if StrictJSON([]byte(b), &q, 2048) == nil {
			t.Fatal(b)
		}
	}
	r := Registration{1, "https://relay.example/", Random(16), Random(32), Random(32)}
	if r.Validate() != nil {
		t.Fatal("registration")
	}
	r.Admission = r.AgentToken
	if r.Validate() == nil {
		t.Fatal("shared roles")
	}
}

func TestControlNestingIsBounded(t *testing.T) {
	var out any
	if StrictJSON([]byte(strings.Repeat("[", 12)+"0"+strings.Repeat("]", 12)), &out, 2048) == nil {
		t.Fatal("deep control data accepted")
	}
}
