package api

import (
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"mime"
	"net/http"
	"strings"
)

func controlError(w http.ResponseWriter, err error) {
	code := err.Error()
	status := 503
	switch code {
	case "permission_denied":
		status = 403
	case "invalid_request":
		status = 400
	case "unsupported":
		status = 409
	case "player_unavailable", "target_unavailable":
		status = 404
	case "stale_target", "request_conflict":
		status = 409
	case "control_busy", "control_limited":
		status = 429
	case "backend_unavailable", "backend_failure", "unknown_outcome":
	default:
		code = "backend_failure"
	}
	errorJSON(w, status, code)
}
func (s *Server) controlsRequest(w http.ResponseWriter, r *http.Request, token string) {
	if s.Controls == nil {
		errorJSON(w, 404, "unsupported")
		return
	}
	if r.URL.RawQuery != "" || r.URL.ForceQuery || r.URL.EscapedPath() != r.URL.Path {
		errorJSON(w, 400, "invalid_request")
		return
	}
	client := s.Store.ClientIdentity(token)
	if client == "" {
		errorJSON(w, 403, "permission_denied")
		return
	}
	parts := strings.Split(strings.TrimPrefix(r.URL.Path, "/api/v1/"), "/")
	domain := parts[0]
	if domain != "media" && domain != "audio" {
		errorJSON(w, 404, "not_found")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 1024)
	body, e := io.ReadAll(r.Body)
	if e != nil {
		errorJSON(w, 400, "invalid_request")
		return
	}
	if r.Method == "GET" {
		if len(body) != 0 {
			errorJSON(w, 400, "invalid_request")
			return
		}
		if len(parts) == 4 && domain == "media" && parts[1] == "artwork" && controls.ID.MatchString(parts[2]) && controls.ID.MatchString(parts[3]) {
			state, e := s.Controls.Media(r.Context(), client)
			if e != nil {
				controlError(w, e)
				return
			}
			allowed := false
			for _, p := range state.Players {
				if p.ID == parts[2] && p.Artwork == parts[3] {
					allowed = true
				}
			}
			art, ok := s.Controls.Art.Get(parts[3])
			if !allowed || !ok {
				errorJSON(w, 404, "target_unavailable")
				return
			}
			w.Header().Set("Content-Type", art.Type)
			w.Header().Set("X-Content-Type-Options", "nosniff")
			_, _ = w.Write(art.Data)
			return
		}
		if len(parts) != 1 {
			errorJSON(w, 404, "not_found")
			return
		}
		var value any
		if domain == "media" {
			value, e = s.Controls.Media(r.Context(), client)
		} else {
			value, e = s.Controls.Audio(r.Context(), client)
		}
		if e != nil {
			controlError(w, e)
			return
		}
		b, e := json.Marshal(value)
		if e != nil || len(b) > 65536 {
			errorJSON(w, 503, "backend_failure")
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(b)
		return
	}
	if r.Method != "POST" {
		errorJSON(w, 405, "method_not_allowed")
		return
	}
	if len(parts) != 2 || parts[1] != "control" {
		errorJSON(w, 404, "not_found")
		return
	}
	kind, params, e := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if e != nil || kind != "application/json" || len(params) > 1 || (len(params) == 1 && !strings.EqualFold(params["charset"], "utf-8")) {
		errorJSON(w, 400, "invalid_request")
		return
	}
	var q controls.Operation
	if protocol.StrictJSON(body, &q, 1024) != nil {
		errorJSON(w, 400, "invalid_request")
		return
	}
	result, e := s.Controls.Command(r.Context(), client, domain, q)
	if e != nil {
		controlError(w, e)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(202)
	_ = json.NewEncoder(w).Encode(result)
}
