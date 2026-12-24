package api

import (
	"encoding/base64"
	"errors"
	"net/http"
	"regexp"
	"strings"

	"dsh/accountservice/internal/store"
)

const (
	nonceBytes         = 12
	maxCiphertextBytes = 64 * 1024
	vaultsPath         = "/v1/pairing/vaults"
)

var (
	base64Pattern        = regexp.MustCompile("^[A-Za-z0-9+/]*={0,2}$")
	keyIDPattern         = regexp.MustCompile("^[0-9a-fA-F]{8}$")
	hostIDPattern        = regexp.MustCompile("^[A-Za-z0-9_-]{1,40}$")
	vaultHostPathPattern = regexp.MustCompile("^" + vaultsPath + "/([^/]+)$")
)

func (s *Server) routePairingVaults(w http.ResponseWriter, r *http.Request, path, method, userID string) {
	if path == vaultsPath {
		switch method {
		case http.MethodPost:
			s.uploadVaultForHost(w, r, userID)
		case http.MethodGet:
			s.listVaults(w, r, userID)
		default:
			WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
		}
		return
	}
	if m := vaultHostPathPattern.FindStringSubmatch(path); m != nil && method == http.MethodDelete {
		if !hostIDPattern.MatchString(m[1]) {
			WriteError(w, s.log, errBadReq)
			return
		}
		s.writeEmptyOrErr(w, s.store.DeletePairingVault(r.Context(), userID, m[1]))
		return
	}
	WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
}

func (s *Server) uploadVault(w http.ResponseWriter, r *http.Request, userID string) {
	s.uploadVaultSlot(w, r, userID, false)
}

func (s *Server) uploadVaultForHost(w http.ResponseWriter, r *http.Request, userID string) {
	s.uploadVaultSlot(w, r, userID, true)
}

func (s *Server) uploadVaultSlot(w http.ResponseWriter, r *http.Request, userID string, needHost bool) {
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	hostID := store.LegacyHostID
	if needHost {
		hostID, _ = fieldString(body, "hostId")
		if !hostIDPattern.MatchString(hostID) {
			WriteError(w, s.log, errBadReq)
			return
		}
	}
	ct, _ := fieldString(body, "ciphertext")
	nonce, _ := fieldString(body, "nonce")
	kid, _ := fieldString(body, "keyId")
	if ct == "" || nonce == "" || kid == "" {
		WriteError(w, s.log, errBadReq)
		return
	}
	if len(ct) > maxCiphertextBytes && utf16UnitsExceed([]byte(ct), maxCiphertextBytes) {
		WriteError(w, s.log, errTooLarge)
		return
	}
	if nonceByteLength(nonce) != nonceBytes || !keyIDPattern.MatchString(kid) {
		WriteError(w, s.log, errBadReq)
		return
	}
	err = s.store.SavePairingVault(r.Context(), userID, hostID, ct, nonce, strings.ToLower(kid))
	if errors.Is(err, store.ErrPairingVaultHostLimit) {
		WriteError(w, s.log, apiError(http.StatusConflict, "vault_limit"))
		return
	}
	s.writeEmptyOrErr(w, err)
}

type vaultResponse struct {
	Ciphertext string `json:"ciphertext"`
	Nonce      string `json:"nonce"`
	KeyID      string `json:"keyId"`
	UpdatedAt  int64  `json:"updatedAt"`
}
type vaultEntry struct {
	HostID     string `json:"hostId"`
	Ciphertext string `json:"ciphertext"`
	Nonce      string `json:"nonce"`
	KeyID      string `json:"keyId"`
	UpdatedAt  int64  `json:"updatedAt"`
}
type vaultListResponse struct {
	Vaults []vaultEntry `json:"vaults"`
}

func (s *Server) readVault(w http.ResponseWriter, r *http.Request, userID string) {
	v, found, err := s.store.LoadPairingVault(r.Context(), userID, store.LegacyHostID)
	if s.fail(w, err) {
		return
	}
	if !found {
		WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
		return
	}
	WriteJSON(w, http.StatusOK, vaultResponse{Ciphertext: v.Ciphertext, Nonce: v.Nonce, KeyID: v.KeyID, UpdatedAt: v.UpdatedAt})
}

func (s *Server) listVaults(w http.ResponseWriter, r *http.Request, userID string) {
	vaults, err := s.store.ListPairingVaults(r.Context(), userID)
	if s.fail(w, err) {
		return
	}
	entries := make([]vaultEntry, 0, len(vaults))
	for _, v := range vaults {
		entries = append(entries, vaultEntry{HostID: v.HostID, Ciphertext: v.Ciphertext, Nonce: v.Nonce, KeyID: v.KeyID, UpdatedAt: v.UpdatedAt})
	}
	WriteJSON(w, http.StatusOK, vaultListResponse{Vaults: entries})
}

func nonceByteLength(v string) int {
	if len(v)%4 != 0 || !base64Pattern.MatchString(v) {
		return 0
	}
	decoded, err := base64.StdEncoding.DecodeString(v)
	if err != nil {
		return 0
	}
	return len(decoded)
}
