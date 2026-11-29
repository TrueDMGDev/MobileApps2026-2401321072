package broker

import (
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"time"
	"unicode"
	"unicode/utf8"
)

const MaxInvitations = 64 // includes bounded recovery receipts
const RecoveryLifetime = 10 * time.Minute

var ErrInvitation = errors.New("invitation unavailable or recovery rejected")

// No invitation or recovery plaintext is stored. The response contains encrypted
// registration credentials and can only be opened with the agent's recovery key.
type InvitationEntry struct {
	ID           string           `json:"id"`
	Name         string           `json:"name"`
	TokenHash    string           `json:"tokenHash"`
	ExpiresAt    int64            `json:"expiresAt"`
	RedeemedAt   int64            `json:"redeemedAt,omitempty"`
	RecoveryHash string           `json:"recoveryHash,omitempty"`
	Receipt      protocol.Receipt `json:"receipt,omitempty"`
}

func labelValid(s string) bool {
	if s == "" || len(s) > 80 || !utf8.ValidString(s) {
		return false
	}
	for _, c := range s {
		if unicode.IsControl(c) {
			return false
		}
	}
	return true
}
func (i InvitationEntry) valid() bool {
	if !protocol.Route(i.ID) || !labelValid(i.Name) || len(i.TokenHash) != 64 || i.ExpiresAt <= 0 {
		return false
	}
	if i.RedeemedAt == 0 {
		return i.RecoveryHash == "" && i.Receipt.Sealed == ""
	}
	return i.RedeemedAt > 0 && len(i.RecoveryHash) == 64 && i.Receipt.Version == 1 && len(i.Receipt.Sealed) > 0 && len(i.Receipt.Sealed) <= 4096
}
func (i InvitationEntry) expires() int64 {
	if i.RedeemedAt > 0 {
		return i.RedeemedAt + RecoveryLifetime.Milliseconds()
	}
	return i.ExpiresAt
}
func Invite(c Config, name string, ttl time.Duration, now time.Time) (protocol.Invitation, error) {
	origin, e := protocol.CanonicalOrigin(c.PublicURL)
	if e != nil || !labelValid(name) || ttl < 30*time.Second || ttl > 15*time.Minute {
		return protocol.Invitation{}, protocol.ErrInvalid
	}
	i := protocol.Invitation{Version: 1, Origin: origin, ID: protocol.Random(16), Token: protocol.Random(32), ExpiresAt: now.Add(ttl).UnixMilli()}
	e = update(c, func(r *Registry) error {
		kept := r.Invitations[:0]
		for _, old := range r.Invitations {
			if old.expires() > now.UnixMilli() {
				kept = append(kept, old)
			}
		}
		r.Invitations = kept
		if len(kept) >= MaxInvitations {
			return errors.New("invitation limit reached; revoke old invitations or wait for expiry")
		}
		r.Invitations = append(r.Invitations, InvitationEntry{ID: i.ID, Name: name, TokenHash: hash(i.Token), ExpiresAt: i.ExpiresAt})
		return nil
	})
	if e != nil {
		return protocol.Invitation{}, e
	}
	return i, nil
}
func RevokeInvitation(c Config, id string) error {
	return update(c, func(r *Registry) error {
		for n, i := range r.Invitations {
			if i.ID == id {
				r.Invitations = append(r.Invitations[:n], r.Invitations[n+1:]...)
				return nil
			}
		}
		return ErrInvitation
	})
}
func Redeem(c Config, q protocol.Redemption, now time.Time) (protocol.Receipt, error) {
	var receipt protocol.Receipt
	origin, e := protocol.CanonicalOrigin(c.PublicURL)
	if e != nil || q.Version != 1 || q.Origin != origin || !protocol.Route(q.ID) || !protocol.Token(q.Token) || !protocol.Token(q.Recovery) || q.Token == q.Recovery {
		return receipt, ErrInvitation
	}
	e = update(c, func(r *Registry) error {
		for n := range r.Invitations {
			i := &r.Invitations[n]
			if i.ID != q.ID {
				continue
			}
			if !authorized(q.Token, i.TokenHash) || now.UnixMilli() >= i.expires() {
				return ErrInvitation
			}
			if i.RedeemedAt != 0 {
				if !authorized(q.Recovery, i.RecoveryHash) {
					return ErrInvitation
				}
				receipt = i.Receipt
				return nil
			}
			if len(r.Entries) >= c.MaxRegistrations {
				return ErrInvitation
			}
			reg := protocol.Registration{Version: 1, URL: origin, Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
			var err error
			receipt, err = protocol.SealRegistration(reg, q.Recovery, q.ID)
			if err != nil {
				return err
			}
			r.Entries = append(r.Entries, Entry{reg.Route, i.Name, now.UnixMilli(), hash(reg.AgentToken), hash(reg.Admission)})
			i.RedeemedAt = now.UnixMilli()
			i.RecoveryHash = hash(q.Recovery)
			i.Receipt = receipt
			return nil
		}
		return ErrInvitation
	})
	if e != nil {
		return protocol.Receipt{}, e
	}
	return receipt, nil
}
