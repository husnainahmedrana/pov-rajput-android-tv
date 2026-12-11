package main

import (
	"container/list"
	"context"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"sync"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// A piece store with a size cap: one file per piece, and when complete pieces pass the cap the least recently used
// ones are deleted and the client is told they're gone (they download again if the player comes back to them).
type pieceStore struct {
	dir    string
	cap    int64
	client *torrent.Client

	mu      sync.Mutex
	lru     *list.List // of *entry, front = most recently used
	entries map[pieceKey]*entry
	used    int64
}

type pieceKey struct {
	hash  metainfo.Hash
	index int
}

type entry struct {
	key  pieceKey
	size int64
	elem *list.Element
}

func newPieceStore(dir string, capBytes int64) *pieceStore {
	_ = os.MkdirAll(dir, 0o700)
	return &pieceStore{dir: dir, cap: capBytes, lru: list.New(), entries: map[pieceKey]*entry{}}
}

func (s *pieceStore) OpenTorrent(_ context.Context, _ *metainfo.Info, ih metainfo.Hash) (storage.TorrentImpl, error) {
	tdir := filepath.Join(s.dir, ih.HexString())
	if err := os.MkdirAll(tdir, 0o700); err != nil {
		return storage.TorrentImpl{}, err
	}
	return storage.TorrentImpl{
		Piece: func(p metainfo.Piece) storage.PieceImpl {
			return &piece{s: s, key: pieceKey{ih, p.Index()}, path: filepath.Join(tdir, strconv.Itoa(p.Index())), size: p.Length()}
		},
		Close: func() error {
			s.mu.Lock()
			for k, en := range s.entries {
				if k.hash == ih {
					s.lru.Remove(en.elem)
					s.used -= en.size
					delete(s.entries, k)
				}
			}
			s.mu.Unlock()
			return os.RemoveAll(tdir)
		},
	}, nil
}

func (s *pieceStore) Close() error { return nil }

func (s *pieceStore) touch(k pieceKey) {
	s.mu.Lock()
	if en := s.entries[k]; en != nil {
		s.lru.MoveToFront(en.elem)
	}
	s.mu.Unlock()
}

func (s *pieceStore) complete(k pieceKey, size int64, path string) {
	var evicted []pieceKey
	s.mu.Lock()
	if s.entries[k] == nil {
		en := &entry{key: k, size: size}
		en.elem = s.lru.PushFront(en)
		s.entries[k] = en
		s.used += size
	}
	for s.used > s.cap && s.lru.Len() > 1 {
		back := s.lru.Back().Value.(*entry)
		if back.key == k {
			break
		}
		s.lru.Remove(back.elem)
		delete(s.entries, back.key)
		s.used -= back.size
		evicted = append(evicted, back.key)
	}
	s.mu.Unlock()
	for _, e := range evicted {
		_ = os.Remove(filepath.Join(s.dir, e.hash.HexString(), strconv.Itoa(e.index)))
	}
	if len(evicted) > 0 && s.client != nil {
		// Outside the storage call: the client takes its own lock to learn the pieces are gone.
		go func(keys []pieceKey) {
			for _, e := range keys {
				if t, ok := s.client.Torrent(e.hash); ok && t.Info() != nil {
					t.Piece(e.index).UpdateCompletion()
				}
			}
		}(evicted)
	}
}

func (s *pieceStore) forget(k pieceKey) {
	s.mu.Lock()
	if en := s.entries[k]; en != nil {
		s.lru.Remove(en.elem)
		s.used -= en.size
		delete(s.entries, k)
	}
	s.mu.Unlock()
}

func (s *pieceStore) has(k pieceKey) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.entries[k] != nil
}

type piece struct {
	s    *pieceStore
	key  pieceKey
	path string
	size int64
}

func (p *piece) ReadAt(b []byte, off int64) (int, error) {
	f, err := os.Open(p.path)
	if err != nil {
		return 0, io.ErrUnexpectedEOF
	}
	defer f.Close()
	p.s.touch(p.key)
	n, err := f.ReadAt(b, off)
	if err == io.EOF && off+int64(n) >= p.size {
		err = nil
		if n < len(b) {
			err = io.EOF
		}
	}
	return n, err
}

func (p *piece) WriteAt(b []byte, off int64) (int, error) {
	f, err := os.OpenFile(p.path, os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	return f.WriteAt(b, off)
}

func (p *piece) MarkComplete() error {
	p.s.complete(p.key, p.size, p.path)
	return nil
}

func (p *piece) MarkNotComplete() error {
	p.s.forget(p.key)
	return nil
}

func (p *piece) Completion() storage.Completion {
	return storage.Completion{Ok: true, Complete: p.s.has(p.key)}
}
