package api

import (
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"mime"
	"net/http"
	"strings"
)

func actionError(w http.ResponseWriter, e error) {
	code := e.Error()
	status := 409
	switch code {
	case "invalid_request":
		status = 400
	case "action_unauthorized":
		status = 403
	case "execution_unknown":
		status = 404
	case "action_busy", "action_limited":
		status = 429
	case "action_unavailable":
		status = 503
	case "action_disabled", "confirmation_required", "confirmation_not_required", "request_conflict":
	default:
		code = "action_unavailable"
		status = 503
	}
	errorJSON(w, status, code)
}
func (s *Server) actionRequest(w http.ResponseWriter, r *http.Request, token string) {
	if s.Actions == nil {
		errorJSON(w, 404, "unsupported")
		return
	}
	if r.URL.RawQuery != "" || r.URL.ForceQuery || r.URL.EscapedPath() != r.URL.Path {
		errorJSON(w, 400, "invalid_request")
		return
	}
	client := s.Store.ClientIdentity(token)
	if client == "" {
		errorJSON(w, 403, "action_unauthorized")
		return
	}
	parts := strings.Split(strings.TrimPrefix(r.URL.Path, "/api/v1/"), "/")
	write := func(status int, value any) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(value)
	}
	if r.Method == "GET" {
		r.Body = http.MaxBytesReader(w, r.Body, 1024)
		b, e := io.ReadAll(r.Body)
		if e != nil || len(b) != 0 {
			errorJSON(w, 400, "invalid_request")
			return
		}
		if len(parts) == 2 && parts[0] == "executions" && actions.IDPattern.MatchString(parts[1]) {
			v, e := s.Actions.Status(client, parts[1])
			if e != nil {
				actionError(w, e)
				return
			}
			write(200, v)
			return
		}
		if parts[0] == "actions" && (len(parts) == 1 || len(parts) == 2 && actions.IDPattern.MatchString(parts[1])) {
			list, e := s.Actions.Discover(client)
			if e != nil {
				actionError(w, e)
				return
			}
			if len(parts) == 1 {
				write(200, map[string]any{"actions": list})
				return
			}
			for _, a := range list {
				if a.ID == parts[1] {
					write(200, a)
					return
				}
			}
			errorJSON(w, 404, "action_unavailable")
			return
		}
		errorJSON(w, 404, "not_found")
		return
	}
	if r.Method != "POST" {
		errorJSON(w, 405, "method_not_allowed")
		return
	}
	if len(parts) != 3 || parts[0] != "actions" || !actions.IDPattern.MatchString(parts[1]) || (parts[2] != "execute" && parts[2] != "confirmations") {
		errorJSON(w, 404, "not_found")
		return
	}
	content, params, e := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if e != nil || content != "application/json" || len(params) > 1 || len(params) == 1 && !strings.EqualFold(params["charset"], "utf-8") {
		errorJSON(w, 400, "invalid_request")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 1024)
	b, e := io.ReadAll(r.Body)
	var q struct {
		RequestID    string `json:"requestId"`
		Confirmation string `json:"confirmation,omitempty"`
	}
	if e != nil || protocol.StrictJSON(b, &q, 1024) != nil {
		errorJSON(w, 400, "invalid_request")
		return
	}
	if parts[2] == "confirmations" {
		if q.Confirmation != "" {
			errorJSON(w, 400, "invalid_request")
			return
		}
		v, e := s.Actions.Confirm(client, parts[1], q.RequestID)
		if e != nil {
			actionError(w, e)
			return
		}
		write(201, v)
		return
	}
	v, e := s.Actions.Execute(client, parts[1], q.RequestID, q.Confirmation)
	if e != nil {
		actionError(w, e)
		return
	}
	write(202, v)
}
