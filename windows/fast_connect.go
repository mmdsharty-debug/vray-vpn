package main

import (
	"context"
	"errors"
	"time"
)

// A successful health check transfers ownership of its existing process
// to the session. Never tear down a working route to probe it again.
type candidate struct {
	job    task
	proc   *process
	cancel context.CancelFunc
	ms     int
}

type attempt struct {
	index int
	proc  *process
	ms    int
	err   error
}

// Candidates are already sorted by the most recent measured delay. Give
// the first a head start, and cap simultaneous Xray instances at two.
func (a *App) selectRoute(ctx context.Context, d Data, jobs []task) (candidate, []task, error) {
	if ctx.Err() != nil {
		return candidate{}, nil, ctx.Err()
	}
	if len(jobs) == 0 {
		return candidate{}, nil, badFeed
	}
	if jobs[0].Node.ID == "warp" {
		return candidate{job: jobs[0]}, nil, nil
	}
	results := make(chan attempt, 2)
	active := make(map[int]context.CancelFunc)
	failed := make([]bool, len(jobs))
	next := 0
	launch := func() {
		i := next
		next++
		run, cancel := context.WithCancel(ctx)
		active[i] = cancel
		go func() {
			t := jobs[i]
			limit := d.Feed.TestMax
			if limit == 0 {
				limit = 18000
			}
			probe, finish := context.WithTimeout(run, time.Duration(limit)*time.Millisecond)
			defer finish()
			p, err := a.engine.xray(run, t)
			ms := -1
			if err == nil {
				ms, err = a.engine.check(probe, t.Port, d.Feed.Ping)
			}
			if probe.Err() != nil {
				err = errors.New("زمان سنجش مسیر تمام شد.")
			}
			results <- attempt{i, p, ms, err}
		}()
	}
	// Join every reader before another goroutine can wipe the shared input.
	defer func() {
		for _, cancel := range active {
			cancel()
		}
		for range active {
			r := <-results
			r.proc.stop()
		}
	}()
	launch()
	timer := time.NewTimer(180 * time.Millisecond)
	defer timer.Stop()
	var last error
	for len(active) > 0 {
		var startNext <-chan time.Time
		if len(active) < 2 && next < len(jobs) {
			startNext = timer.C
		}
		select {
		case <-ctx.Done():
			return candidate{}, nil, ctx.Err()
		case <-startNext:
			launch()
		case r := <-results:
			cancel := active[r.index]
			delete(active, r.index)
			t := jobs[r.index]
			if r.err == nil && ctx.Err() == nil {
				a.mark(t.Node.ID, r.ms)
				var remaining []task
				for i, job := range jobs {
					if i != r.index && !failed[i] {
						remaining = append(remaining, job)
					}
				}
				return candidate{t, r.proc, cancel, r.ms}, remaining, nil
			}
			cancel()
			r.proc.stop()
			if ctx.Err() != nil {
				return candidate{}, nil, ctx.Err()
			}
			last = r.err
			failed[r.index] = true
			a.mark(t.Node.ID, -1)
			if next < len(jobs) {
				launch()
				timer.Reset(180 * time.Millisecond)
			}
		}
	}
	return candidate{}, nil, last
}
