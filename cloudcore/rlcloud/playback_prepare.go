package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"github.com/shirou/gopsutil/v4/disk"
)

type preparationTransfer struct {
	ctx      context.Context
	cancel   context.CancelFunc
	lastData atomic.Int64
	lastPoll atomic.Int64
	received atomic.Int64
	total    atomic.Int64
	mu       sync.Mutex
	state    string
	result   map[string]interface{}
}

var preparations = struct {
	sync.Mutex
	next  int
	tasks map[int]*preparationTransfer
	lanes chan struct{}
}{next: 1, tasks: make(map[int]*preparationTransfer), lanes: make(chan struct{}, 2)}

func preparedCacheValid(cachePath string, size int64, version objectVersion) bool {
	info, err := os.Lstat(cachePath)
	if err != nil || !info.Mode().IsRegular() || info.Size() != size {
		return false
	}
	proof, proofErr := os.ReadFile(cachePath + ".version")
	if proofErr == nil {
		return string(proof) == preparedCacheProof(info, version) &&
			(version.id != "" || !knownCacheTime(version).IsZero() || time.Since(info.ModTime()) < 2*time.Minute)
	}
	modified := knownCacheTime(version)
	return !modified.IsZero() && !info.ModTime().Before(modified)
}

func knownCacheTime(version objectVersion) time.Time {
	modified, timeErr := time.Parse(time.RFC3339Nano, version.modified)
	if timeErr != nil {
		return time.Time{}
	}
	return modified
}

func preparedCacheProof(info os.FileInfo, version objectVersion) string {
	digest := sha256.Sum256(fmt.Appendf(nil, "%d:%d\n%s\n%s\n%s", info.Size(), info.ModTime().UnixNano(),
		version.id, version.modified, version.checksums))
	return fmt.Sprintf("%x", digest)
}

func rememberPreparedCache(cachePath string, version objectVersion) {
	if info, err := os.Lstat(cachePath); err == nil && info.Mode().IsRegular() {
		_ = os.WriteFile(cachePath+".version", []byte(preparedCacheProof(info, version)), 0o600)
	}
}

func checkPreparationSpace(folder string, size int64) error {
	free, err := disk.Usage(folder)
	if err != nil {
		return errors.New("无法确认网盘缓存盘剩余空间")
	}
	if free.Free < uint64(size)+(64<<20) {
		return errors.New("网盘缓存盘剩余空间不足")
	}
	return nil
}

func (p *preparationTransfer) Write(data []byte) (int, error) {
	p.received.Add(int64(len(data)))
	p.lastData.Store(time.Now().UnixNano())
	return len(data), nil
}

func (p *preparationTransfer) run(h *storageHandle, rel string, requireCache bool) {
	defer h.release()
	defer func() { <-preparations.lanes }()
	workerCtx, cancel := context.WithCancel(p.ctx)
	defer cancel()
	p.lastData.Store(time.Now().UnixNano())
	p.lastPoll.Store(time.Now().UnixNano())
	go func() {
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-workerCtx.Done():
				return
			case <-ticker.C:
				if requireCache && time.Since(time.Unix(0, p.lastPoll.Load())) > 30*time.Second {
					p.cancel()
					return
				}
				if time.Since(time.Unix(0, p.lastData.Load())) > 45*time.Second {
					cancel()
					return
				}
			}
		}
	}()
	var result map[string]interface{}
	ext := strings.ToLower(path.Ext(rel))
	if !requireCache && (ext == ".wav" || ext == ".wave") {
		ranged := h.local != nil || h.drv.Config().Name == "WebDav"
		if _, commercial := providers[h.drv.Config().Name]; commercial {
			ctx, done := context.WithTimeout(workerCtx, 12*time.Second)
			var err error
			ranged, err = h.supportsRange(ctx, rel)
			done()
			if err != nil {
				result = map[string]interface{}{"ok": false, "error": "无法验证网盘文件的分段下载能力"}
			}
		}
		if ranged {
			result = map[string]interface{}{"ok": true, "path": sourceScheme + h.sourceID + "/" + rel, "mode": "range"}
		}
	}
	if result == nil && workerCtx.Err() == nil {
		raw := fetchFileContext(workerCtx, h, rel, 0, p)
		_ = json.Unmarshal([]byte(C.GoString(raw)), &result)
		C.free(unsafe.Pointer(raw))
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	switch {
	case p.ctx.Err() != nil:
		p.state = "cancelled"
	case workerCtx.Err() != nil:
		p.state = "error"
		p.result = map[string]interface{}{"error": "网盘下载长时间没有收到数据"}
	case result["ok"] == true:
		p.state = "ready"
		p.result = result
	default:
		p.state = "error"
		message, _ := result["error"].(string)
		switch message {
		case "网盘缓存盘剩余空间不足", "无法确认网盘缓存盘剩余空间", "网盘未提供音频文件大小",
			"无法验证网盘文件的分段下载能力", "无法取得网盘文件地址", "无法连接网盘下载地址":
		default:
			// Network errors may embed a signed URL, and file errors may
			// include a private local path. Neither belongs in playback status.
			message = "无法准备网盘音频，请检查网盘连接和缓存盘"
		}
		p.result = map[string]interface{}{"error": message}
	}
}

//export rlcloud_playback_begin
func rlcloud_playback_begin(handle C.int, filePath *C.char, requireCache C.int) C.int {
	select {
	case preparations.lanes <- struct{}{}:
	default:
		return 0
	}
	h := acquire(int(handle))
	if h == nil {
		<-preparations.lanes
		return 0
	}
	rel, err := h.relative(C.GoString(filePath))
	if err != nil || rel == "" {
		h.release()
		<-preparations.lanes
		return 0
	}
	ctx, cancel := context.WithCancel(context.Background())
	p := &preparationTransfer{ctx: ctx, cancel: cancel, state: "running"}
	preparations.Lock()
	id := preparations.next
	preparations.next++
	preparations.tasks[id] = p
	preparations.Unlock()
	go p.run(h, rel, requireCache != 0)
	return C.int(id)
}

func lookupPreparation(id C.int) *preparationTransfer {
	preparations.Lock()
	defer preparations.Unlock()
	return preparations.tasks[int(id)]
}

//export rlcloud_playback_status
func rlcloud_playback_status(id C.int) *C.char {
	p := lookupPreparation(id)
	if p == nil {
		return jsonValue(map[string]interface{}{"state": "cancelled", "bytes": 0, "total": 0})
	}
	p.lastPoll.Store(time.Now().UnixNano())
	p.mu.Lock()
	defer p.mu.Unlock()
	reply := map[string]interface{}{"state": p.state, "bytes": p.received.Load(), "total": p.total.Load()}
	for _, key := range []string{"mode", "path", "error", "reused"} {
		if value, present := p.result[key]; present {
			reply[key] = value
		}
	}
	return jsonValue(reply)
}

//export rlcloud_playback_cancel
func rlcloud_playback_cancel(id C.int) {
	if p := lookupPreparation(id); p != nil {
		p.cancel()
		p.mu.Lock()
		if p.state == "running" {
			p.state = "cancelled"
		}
		p.mu.Unlock()
	}
}

//export rlcloud_playback_close
func rlcloud_playback_close(id C.int) {
	preparations.Lock()
	p := preparations.tasks[int(id)]
	delete(preparations.tasks, int(id))
	preparations.Unlock()
	if p != nil {
		p.cancel()
	}
}
