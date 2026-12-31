//! Only fixed-size primitives enter the shared work queue. The coordinator
//! discovers blocks and consumes completed ranges in original member order.
use super::*;
use std::collections::VecDeque;
use std::ops::Range;
use std::sync::{mpsc::{channel, Receiver, Sender}, Arc, Mutex};

const BATCH: usize = 8192;
const MAX_BLOCKS: usize = 512;
type Position = (usize, usize); // block index, member index
type Answer = Result<Group, String>;

struct Job {
    block: usize,
    id: u64,
    members: Range<usize>,
}

struct Request {
    jobs: Vec<Job>,
    reply: Sender<Answer>,
}

pub(super) struct Pool {
    send: Sender<Request>,
    limit: usize,
}

pub(super) fn with_pool<T>(
    d: &Drawing, layers: &HashSet<u64>, parallel: bool, encode: impl FnOnce(&Pool) -> T,
) -> T {
    let (send, requests) = channel::<Request>();
    if !parallel { return encode(&Pool { send, limit: 0 }); }
    std::thread::scope(|scope| {
        let mut limit = 0;
        let requests = Arc::new(Mutex::new(requests));
        let cores = std::thread::available_parallelism().map_or(4, |n| n.get());
        for _ in 1..cores.min(5) {
            let queue = Arc::clone(&requests);
            let worker = std::thread::Builder::new().name("dwg-block".into());
            if worker.spawn_scoped(scope, move || loop {
                // Release the receiver lock before decoding the request.
                let next = queue.lock().unwrap().recv();
                let Ok(request) = next else { break; };
                if request.reply.send(prepare(d, layers, request.jobs)).is_err() { break; }
            }).is_err() { break; }
            limit += 2;
        }
        encode(&Pool { send, limit })
    })
}

pub(super) struct Run {
    first: Position,
    pub end: usize,
    pub visible: u32,
    pub last_start: usize,
    bytes: Range<usize>,
}

#[derive(Default)]
struct Group {
    runs: VecDeque<Run>,
    bytes: Vec<u8>,
}

pub(super) struct Window {
    pub next: Position,
    cursor: Position,
    staged: Vec<Job>,
    members: usize,
    pending: VecDeque<(Position, Receiver<Answer>)>,
    current: Group,
}

impl Window {
    pub fn new(pool: &Pool) -> Self {
        Self {
            next: if pool.limit == 0 { (usize::MAX, 0) } else { (1, 0) },
            cursor: (1, 0),
            staged: Vec::new(),
            members: 0,
            pending: VecDeque::new(),
            current: Group::default(),
        }
    }

    pub fn take(&mut self, position: Position) -> Option<(Run, &[u8])> {
        if self.current.runs.front()?.first != position { return None; }
        let run = self.current.runs.pop_front()?;
        let bytes = &self.current.bytes[run.bytes.clone()];
        Some((run, bytes))
    }

    // During discovery, dispatch full groups only. Flush a partial group
    // when the coordinator actually reaches the next unprepared block.
    pub fn submit(&mut self, d: &Drawing, pool: &Pool, ids: &[u64], flush: bool) -> Result<(), String> {
        while self.pending.len() < pool.limit {
            while self.cursor.0 < ids.len() && self.staged.len() < MAX_BLOCKS && self.members < BATCH {
                let (block, first) = self.cursor;
                let id = ids[block];
                let definition = d.blocks.get(&id).ok_or("Missing large scene block")?;
                let n = definition.members.len();
                self.cursor = (block + 1, 0);
                if definition.external || definition.order_record.is_some() || n == 0 { continue; }
                let end = n.min(first + BATCH - self.members);
                if end < n { self.cursor = (block, end); }
                self.members += end - first;
                self.staged.push(Job { block, id, members: first..end });
            }
            if self.staged.len() < MAX_BLOCKS && self.members < BATCH {
                if !flush { break; }
                let covered = self.pending.back().map_or(self.next, |item| item.0);
                if self.cursor == covered { break; }
            }
            let (reply, receive) = channel();
            let jobs = std::mem::take(&mut self.staged);
            self.members = 0;
            pool.send.send(Request { jobs, reply }).map_err(|_| "Block worker unavailable")?;
            self.pending.push_back((self.cursor, receive));
        }
        Ok(())
    }

    pub fn advance(&mut self, d: &Drawing, pool: &Pool, ids: &[u64]) -> Result<(), String> {
        self.submit(d, pool, ids, true)?;
        let (end, receive) = self.pending.pop_front().ok_or("Missing block group")?;
        self.next = end;
        self.current = receive.recv().map_err(|_| "Block worker failed")??;
        Ok(())
    }
}

fn prepare(d: &Drawing, layers: &HashSet<u64>, jobs: Vec<Job>) -> Answer {
    let reader = &d.objects;
    let data = d.scene_data.as_ref().ok_or("Missing scene section")?;
    let mut group = Group::default();
    let mut last_layer = None;
    for job in jobs {
        let handles = &d.blocks[&job.id].members;
        for i in job.members {
            let handle = handles[i];
            let Some(pos) = d.primitive_offset(handle) else { continue; };
            // Keep large records and multiword modular shorts on the coordinator.
            let Some(&[lo, hi]) = data.get(pos..pos + 2) else { continue; };
            if u16::from_le_bytes([lo, hi]) > 16384 { continue; }
            let (code, mut record) = reader.read_record_at(pos).map_err(|e| e.to_string())?;
            if !matches!(code, OBJ_LINE | OBJ_ARC | OBJ_CIRCLE | OBJ_POINT) { continue; }
            let out = &mut group.bytes;
            if !group.runs.back().is_some_and(|r| r.first.0 == job.block && r.end == i) {
                group.runs.push_back(Run {
                    first: (job.block, i), end: i, visible: 0, last_start: 0,
                    bytes: out.len()..out.len(),
                });
            }
            let run = group.runs.back_mut().unwrap();
            run.end += 1;
            let Some((_, start)) = entity_header(d, layers, &mut last_layer, handle, code,
                &mut record, out)? else { continue; };
            run.last_start = start - run.bytes.start;
            let body = primitive_body(d, code, &mut record, out);
            out[start] = finish_geometry(body, record.check_error().is_ok(), true,
                out, start, code, handle)?;
            run.bytes.end = out.len();
            run.visible += 1;
        }
    }
    Ok(group)
}
