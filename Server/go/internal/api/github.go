package api

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
)

const githubUserAgent = "whale-account"

type githubProfile struct {
	Subject, Login string
	Name, Email    *string
}

type githubClient struct {
	clientID, clientSecret       string
	client                       *http.Client
	tokenURL, userURL, emailsURL string
}

func (c *githubClient) profileFromCode(ctx context.Context, code, redirectURI, codeVerifier string) (githubProfile, error) {
	token, err := c.exchangeCode(ctx, code, redirectURI, codeVerifier)
	if err != nil {
		return githubProfile{}, err
	}
	body, ok := c.get(ctx, c.userURL, token)
	if !ok {
		return githubProfile{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.UseNumber()
	var rec map[string]any
	if err := dec.Decode(&rec); err != nil {
		return githubProfile{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	sub := githubSubject(rec["id"])
	login, _ := rec["login"].(string)
	if sub == "" || login == "" {
		return githubProfile{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	var name *string
	if s, ok := rec["name"].(string); ok && s != "" {
		name = &s
	}
	return githubProfile{Subject: sub, Login: login, Name: name, Email: c.verifiedEmail(ctx, token)}, nil
}

func (c *githubClient) doJSON(ctx context.Context, method, address string, body []byte, headers map[string]string) ([]byte, bool) {
	var r io.Reader
	if body != nil {
		r = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, address, r)
	if err != nil {
		return nil, false
	}
	req.Header.Set("user-agent", githubUserAgent)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := c.client.Do(req)
	if err != nil {
		return nil, false
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return nil, false
	}
	out, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return out, err == nil
}

func (c *githubClient) exchangeCode(ctx context.Context, code, redirectURI, codeVerifier string) (string, error) {
	fields := map[string]string{
		"client_id": c.clientID, "client_secret": c.clientSecret, "code": code, "redirect_uri": redirectURI,
	}
	if codeVerifier != "" {
		fields["code_verifier"] = codeVerifier
	}
	payload, err := json.Marshal(fields)
	if err != nil {
		return "", apiError(http.StatusUnauthorized, "unauthorized")
	}
	body, ok := c.doJSON(ctx, http.MethodPost, c.tokenURL, payload, map[string]string{
		"accept": "application/json", "content-type": "application/json",
	})
	if !ok {
		return "", apiError(http.StatusUnauthorized, "unauthorized")
	}
	var parsed struct {
		AccessToken string `json:"access_token"`
	}
	if json.Unmarshal(body, &parsed) != nil || parsed.AccessToken == "" {
		return "", apiError(http.StatusUnauthorized, "unauthorized")
	}
	return parsed.AccessToken, nil
}

func (c *githubClient) get(ctx context.Context, address, token string) ([]byte, bool) {
	return c.doJSON(ctx, http.MethodGet, address, nil, map[string]string{
		"accept": "application/vnd.github+json", "authorization": "Bearer " + token, "x-github-api-version": "2022-11-28",
	})
}

func (c *githubClient) verifiedEmail(ctx context.Context, token string) *string {
	body, ok := c.get(ctx, c.emailsURL, token)
	if !ok {
		return nil
	}
	var list []struct {
		Primary  bool   `json:"primary"`
		Verified bool   `json:"verified"`
		Email    string `json:"email"`
	}
	if json.Unmarshal(body, &list) != nil {
		return nil
	}
	for _, e := range list {
		if e.Primary && e.Verified && strings.Contains(e.Email, "@") {
			v := e.Email
			return &v
		}
	}
	return nil
}

func githubCodeVerifier(body map[string]any) (string, error) {
	var selected string
	for _, key := range []string{"code_verifier", "codeVerifier"} {
		raw, present := body[key]
		if !present {
			continue
		}
		value, ok := raw.(string)
		if !ok || !validGithubCodeVerifier(value) || selected != "" && selected != value {
			return "", apiError(http.StatusBadRequest, "invalid_request")
		}
		selected = value
	}
	return selected, nil
}

func validGithubCodeVerifier(value string) bool {
	if len(value) < 43 || len(value) > 128 {
		return false
	}
	for _, ch := range value {
		if ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.ContainsRune("-._~", ch) {
			continue
		}
		return false
	}
	return true
}

func githubSubject(v any) string {
	switch t := v.(type) {
	case json.Number:
		return t.String()
	case string:
		return t
	default:
		return ""
	}
}
