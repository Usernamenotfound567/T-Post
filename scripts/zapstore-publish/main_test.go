package main

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/zapstore/zsp/v2"
)

// fakeRetryableError implements zsp.Error (error + Retryable() bool) so the
// retry policy can be tested without a live bunker/relay connection.
type fakeRetryableError struct {
	msg       string
	retryable bool
}

func (e fakeRetryableError) Error() string   { return e.msg }
func (e fakeRetryableError) Retryable() bool { return e.retryable }

var _ zsp.Error = fakeRetryableError{}

func TestShouldRetryPublish(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want bool
	}{
		{"nil error", nil, false},
		{"plain deadline exceeded", context.DeadlineExceeded, true},
		{"wrapped deadline exceeded", errors.Join(errors.New("create signer"), context.DeadlineExceeded), true},
		{"zsp error marked retryable", fakeRetryableError{msg: "rate limited", retryable: true}, true},
		{"zsp error marked not retryable", fakeRetryableError{msg: "invalid config", retryable: false}, false},
		{"plain unrelated error", errors.New("boom"), false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := shouldRetryPublish(c.err); got != c.want {
				t.Errorf("shouldRetryPublish(%v) = %v, want %v", c.err, got, c.want)
			}
		})
	}
}

func TestPublishWithRetry_SucceedsAfterTransientTimeouts(t *testing.T) {
	calls := 0
	publish := func(ctx context.Context, cfg zsp.PublishConfig, apk *zsp.APK, opts zsp.PublishOptions) (*zsp.PublishResult, error) {
		calls++
		if calls < 3 {
			return nil, context.DeadlineExceeded
		}
		return &zsp.PublishResult{AppID: "social.tpost"}, nil
	}

	result, err := publishWithRetry(context.Background(), zsp.PublishConfig{}, nil, zsp.PublishOptions{}, 3, time.Millisecond, publish)
	if err != nil {
		t.Fatalf("expected success on the 3rd attempt, got error: %v", err)
	}
	if result == nil || result.AppID != "social.tpost" {
		t.Fatalf("unexpected result: %+v", result)
	}
	if calls != 3 {
		t.Fatalf("expected exactly 3 calls, got %d", calls)
	}
}

func TestPublishWithRetry_GivesUpAfterMaxAttempts(t *testing.T) {
	calls := 0
	publish := func(ctx context.Context, cfg zsp.PublishConfig, apk *zsp.APK, opts zsp.PublishOptions) (*zsp.PublishResult, error) {
		calls++
		return nil, context.DeadlineExceeded
	}

	_, err := publishWithRetry(context.Background(), zsp.PublishConfig{}, nil, zsp.PublishOptions{}, 3, time.Millisecond, publish)
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected the last error to be returned, got: %v", err)
	}
	if calls != 3 {
		t.Fatalf("expected exactly 3 attempts, got %d", calls)
	}
}

func TestPublishWithRetry_DoesNotRetryNonRetryableErrors(t *testing.T) {
	calls := 0
	permanent := fakeRetryableError{msg: "APK facts changed after Fetch", retryable: false}
	publish := func(ctx context.Context, cfg zsp.PublishConfig, apk *zsp.APK, opts zsp.PublishOptions) (*zsp.PublishResult, error) {
		calls++
		return nil, permanent
	}

	_, err := publishWithRetry(context.Background(), zsp.PublishConfig{}, nil, zsp.PublishOptions{}, 3, time.Millisecond, publish)
	if !errors.Is(err, error(permanent)) {
		t.Fatalf("expected the permanent error back, got: %v", err)
	}
	if calls != 1 {
		t.Fatalf("expected exactly 1 attempt (no retry for a non-retryable error), got %d", calls)
	}
}

func TestPublishWithRetry_SucceedsImmediately(t *testing.T) {
	calls := 0
	publish := func(ctx context.Context, cfg zsp.PublishConfig, apk *zsp.APK, opts zsp.PublishOptions) (*zsp.PublishResult, error) {
		calls++
		return &zsp.PublishResult{AppID: "social.tpost"}, nil
	}

	_, err := publishWithRetry(context.Background(), zsp.PublishConfig{}, nil, zsp.PublishOptions{}, 3, time.Minute, publish)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if calls != 1 {
		t.Fatalf("expected exactly 1 call when the first attempt succeeds, got %d", calls)
	}
}

func TestPublishWithRetry_StopsEarlyWhenContextIsCancelled(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	calls := 0
	publish := func(ctx context.Context, cfg zsp.PublishConfig, apk *zsp.APK, opts zsp.PublishOptions) (*zsp.PublishResult, error) {
		calls++
		if calls == 1 {
			cancel() // simulate SIGTERM arriving between attempt 1 and the retry wait
		}
		return nil, context.DeadlineExceeded
	}

	_, err := publishWithRetry(ctx, zsp.PublishConfig{}, nil, zsp.PublishOptions{}, 5, time.Minute, publish)
	if err == nil {
		t.Fatal("expected an error")
	}
	if calls != 1 {
		t.Fatalf("expected to stop after the cancellation instead of waiting out the retry delay, got %d calls", calls)
	}
}
