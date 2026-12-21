//! The TUN loop. Runs on one thread pinned to the efficiency cores, on a current-thread Tokio
//! runtime: it sleeps in epoll until a DNS packet arrives, answers blocked and cached names
//! inline (a few microseconds), and forwards misses as local tasks. Identical in-flight queries
//! are coalesced into one upstream request.
//!
//! The loop itself ([`serve`]) only sees packets in and packets out, so it runs (and is tested)
//! on any platform; the Android part is the file descriptor around it ([`run`]).

use crate::cache::{FAILURE_STALE_MAX, Key, Lookup};
use crate::health::Kind;
use crate::stats::Action;
use crate::{Shared, dns, packet};
use std::cell::RefCell;
use std::collections::HashMap;
use std::io;
use std::net::SocketAddr;
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};
use tokio::sync::Notify;

/// Largest DNS payload we put into one packet (TUN MTU is 9000).
const MAX_PAYLOAD: usize = 8900;
/// How long the log waits for an app's UID (a binder call, run on the blocking pool so that
/// queries never queue behind it on the DNS thread) before it records the query without one.
/// An upstream answer never waits for it; a local one waits [`LOCAL_UID_WAIT`] at most.
const UID_WAIT: Duration = Duration::from_millis(500);
/// How long a local answer (a block, the cache) waits for its app's UID: the lookup needs the
/// app's socket, which the app closes once answered. Only while the log names apps.
const LOCAL_UID_WAIT: Duration = Duration::from_millis(5);
/// At most this many app lookups queued or running at once; beyond, a query's app is not named
/// (a burst would otherwise queue one binder call per query, each run even after its wait ended).
const MAX_UID_LOOKUPS: usize = 32;
/// At most this many distinct names asked upstream at once; beyond, SERVFAIL at once (a
/// burst of unique names would hold a socket each, from the budget every browser connection shares).
const MAX_INFLIGHT: usize = 512;
/// At most this many apps wait on one name in flight; beyond, SERVFAIL at once (a flood of one
/// name would otherwise hold a growing list of waiters until the answer came).
const MAX_WAITERS: usize = 64;
/// At most this many packets are read before the loop gets its turn: stop requests, forwards
/// and answers run between batches, so a flood of queries cannot hold them back.
pub(crate) const READ_BATCH: usize = 64;

/// The app behind a query: known, or being looked up on the blocking pool.
enum Uid {
    Known(i32),
    Pending(tokio::task::JoinHandle<i32>),
}

impl Uid {
    async fn resolve(self, wait: Duration) -> i32 {
        match self {
            Uid::Known(u) => u,
            Uid::Pending(mut h) => match tokio::time::timeout(wait, &mut h).await {
                Ok(r) => r.unwrap_or(-1),
                Err(_) => {
                    // Not started yet: it never will be (its answer would come too late anyway).
                    h.abort();
                    -1
                }
            },
        }
    }
}

/// The reading side of the TUN device.
pub(crate) trait TunRead {
    /// Waits until packets arrive and hands each one to `f`. `Ok(false)`: end of file (the VPN
    /// interface is gone).
    async fn read_batch(&mut self, buf: &mut [u8], f: &mut dyn FnMut(&[u8])) -> io::Result<bool>;
}

/// The writing side of the TUN device. False: the packet was not written.
pub(crate) trait TunWrite {
    fn write(&self, bytes: &[u8]) -> bool;
}

fn micros(t0: Instant) -> u32 {
    t0.elapsed().as_micros().min(u32::MAX as u128) as u32
}

/// An app waiting for the answer to a query in flight.
struct Pending {
    /// The query's packet up to the end of its question: all an answer made here needs of it
    /// (the rest, up to ~9 KB of padding or options, is not kept per waiter).
    raw: Vec<u8>,
    q: dns::Query,
    client: SocketAddr,
    resolver: SocketAddr,
    uid: Uid,
    t0: Instant,
}

impl Pending {
    fn new(u: &packet::Udp, q: dns::Query, uid: Uid, t0: Instant) -> Self {
        Pending { raw: u.payload[..q.question_end].to_vec(), q, client: u.src, resolver: u.dst, uid, t0 }
    }
}

/// How one [`drain`] ended.
#[cfg(any(unix, test))]
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Drained {
    /// The budget ran out: more packets may be waiting.
    More,
    /// Nothing more to read for now.
    Empty,
    /// End of file: the VPN interface is gone.
    Eof,
}

/// Reads packets with `read` (one per call: its length, 0 at the end of the file) and hands each
/// to `f`, at most `budget` of them.
#[cfg(any(unix, test))]
pub(crate) fn drain(budget: usize, buf: &mut [u8], read: &mut dyn FnMut(&mut [u8]) -> io::Result<usize>, f: &mut dyn FnMut(&[u8])) -> io::Result<Drained> {
    let mut handed = 0;
    while handed < budget {
        match read(buf) {
            Ok(0) => return Ok(Drained::Eof),
            Ok(n) => {
                f(&buf[..n]);
                handed += 1;
            }
            Err(e) => match e.kind() {
                io::ErrorKind::WouldBlock => return Ok(Drained::Empty),
                io::ErrorKind::Interrupted => continue,
                _ => return Err(e),
            },
        }
    }
    Ok(Drained::More)
}

struct Ctx<W> {
    shared: Arc<Shared>,
    tun: W,
    inflight: RefCell<HashMap<(Key, u64), Vec<Pending>>>,
    out: RefCell<Vec<u8>>,
    /// App lookups queued or running ([`MAX_UID_LOOKUPS`]).
    uid_lookups: Arc<AtomicUsize>,
}

/// One app lookup's place among [`MAX_UID_LOOKUPS`], given back when the lookup ends or is
/// dropped unstarted.
struct LookupSlot(Arc<AtomicUsize>);

impl LookupSlot {
    /// A place, or none while [`MAX_UID_LOOKUPS`] are taken.
    fn take(n: &Arc<AtomicUsize>) -> Option<Self> {
        let before = n.fetch_add(1, Ordering::Relaxed);
        let slot = LookupSlot(n.clone());
        (before < MAX_UID_LOOKUPS).then_some(slot)
    }
}

impl Drop for LookupSlot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::Relaxed);
    }
}

#[cfg(not(unix))]
pub fn run(_shared: Arc<Shared>, _fd: i32, _stop: Arc<Notify>) -> io::Result<()> {
    Err(io::Error::new(io::ErrorKind::Unsupported, "the TUN engine only runs on Android"))
}

#[cfg(unix)]
pub use fd::run;

#[cfg(unix)]
mod fd {
    use super::{Drained, READ_BATCH, TunRead, TunWrite, drain, serve};
    use crate::{Shared, cpu};
    use std::io;
    use std::os::fd::{AsRawFd, RawFd};
    use std::sync::Arc;
    use tokio::io::unix::AsyncFd;
    use tokio::sync::Notify;

    /// Owns the descriptor: closes it when the loop ends.
    struct Tun(RawFd);

    impl AsRawFd for Tun {
        fn as_raw_fd(&self) -> RawFd {
            self.0
        }
    }

    impl Drop for Tun {
        fn drop(&mut self) {
            unsafe { libc::close(self.0) };
        }
    }

    struct Reader(AsyncFd<Tun>);

    impl TunRead for Reader {
        async fn read_batch(&mut self, buf: &mut [u8], f: &mut dyn FnMut(&[u8])) -> io::Result<bool> {
            let fd = self.0.as_raw_fd();
            let mut guard = self.0.readable().await?;
            let mut read = |b: &mut [u8]| {
                let n = unsafe { libc::read(fd, b.as_mut_ptr().cast(), b.len()) };
                if n >= 0 { Ok(n as usize) } else { Err(io::Error::last_os_error()) }
            };
            match drain(READ_BATCH, buf, &mut read, f)? {
                // Readiness stays: the next call reads on at once, after the loop's turn.
                Drained::More => Ok(true),
                Drained::Empty => {
                    guard.clear_ready();
                    Ok(true)
                }
                Drained::Eof => Ok(false),
            }
        }
    }

    /// Writes to the descriptor the reader owns. Pending forwards never run after the loop
    /// ended (the local set is not polled again), so this never writes to a closed fd.
    struct Writer(RawFd);

    impl TunWrite for Writer {
        fn write(&self, bytes: &[u8]) -> bool {
            // EAGAIN on a TUN write is practically impossible; the client retries anyway.
            unsafe { libc::write(self.0, bytes.as_ptr().cast(), bytes.len()) >= 0 }
        }
    }

    /// Takes ownership of `fd` (a detached VpnService descriptor) and blocks until `stop` is
    /// notified or the descriptor ends.
    pub fn run(shared: Arc<Shared>, fd: RawFd, stop: Arc<Notify>) -> io::Result<()> {
        *shared.efficiency_cpus.lock() = cpu::pin_current_thread_to_efficiency_cores();
        let tun = Tun(fd);
        unsafe {
            let flags = libc::fcntl(fd, libc::F_GETFL);
            libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
        // Blocking threads run the UID lookups (binder calls); they inherit the CPU affinity. They
        // are kept 120 s, as the proxy's are: with Tokio's 10 s nearly every query burst of a
        // sleeping phone would create a thread and attach it to the JVM anew. An idle thread
        // still wakes once, when it exits.
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .max_blocking_threads(4)
            .thread_keep_alive(std::time::Duration::from_secs(120))
            .build()?;
        let local = tokio::task::LocalSet::new();
        let result = local.block_on(&rt, async {
            // SAFETY: `Tun` owns the descriptor: it stays open until the `Tun` is dropped, which
            // happens with the `AsyncFd`, and `as_raw_fd` always returns that same descriptor.
            let reader = Reader(unsafe { AsyncFd::register(tun) }?);
            serve(shared.clone(), reader, Writer(fd), stop).await
        });
        shared.persist_stats();
        drop(local);
        // A blocking task stuck in a system call (a DoH bootstrap lookup, a binder call) must not
        // hold the service's Pause or Resume.
        rt.shutdown_timeout(std::time::Duration::from_millis(500));
        result
    }
}

/// The loop: answers packets until `stop` is notified or the reader ends. Must run inside a
/// `LocalSet` (forwards are local tasks).
pub(crate) async fn serve<R: TunRead, W: TunWrite + 'static>(shared: Arc<Shared>, mut rx: R, tx: W, stop: Arc<Notify>) -> io::Result<()> {
    let ctx =
        Rc::new(Ctx { shared, tun: tx, inflight: RefCell::new(HashMap::new()), out: RefCell::new(Vec::with_capacity(9000)), uid_lookups: Arc::default() });
    let mut buf = vec![0u8; 65536];
    let handed = std::cell::Cell::new(0usize);
    let mut on_packet = |p: &[u8]| {
        handed.set(handed.get() + 1);
        handle_packet(&ctx, p)
    };
    loop {
        handed.set(0);
        tokio::select! {
            biased;
            _ = stop.notified() => return Ok(()),
            more = rx.read_batch(&mut buf, &mut on_packet) => {
                if !more? {
                    return Ok(());
                }
            }
        }
        // A full batch: more may be waiting, and the forwards and answers it started get their
        // turn first (the reader keeps its readiness, so the next batch is read at once after).
        if handed.get() >= READ_BATCH {
            tokio::task::yield_now().await;
        }
    }
}

fn write_tun<W: TunWrite>(ctx: &Ctx<W>, bytes: &[u8]) {
    if !ctx.tun.write(bytes) {
        ctx.shared.counters.dropped.fetch_add(1, Ordering::Relaxed);
    }
}

/// Sends `payload`, the answer to `q` (`raw`). One too big for the packet, or for a client
/// without EDNS (512 bytes), goes as an empty answer with the TC bit instead, so the app does
/// not wait for its full timeout. EDNS clients take up to the packet limit (Android's resolver
/// reads big datagrams).
fn reply<W: TunWrite>(ctx: &Ctx<W>, client: SocketAddr, resolver: SocketAddr, payload: &[u8], raw: &[u8], q: &dns::Query) {
    let limit = if q.edns { MAX_PAYLOAD } else { 512 };
    // An answer made for an EDNS client (the cache's, or a shared upstream answer) carries an
    // OPT record that a client without EDNS must not get.
    let plain = if q.edns { None } else { dns::without_opt(payload) };
    let payload = plain.as_deref().unwrap_or(payload);
    let truncated;
    let payload = if payload.len() > limit {
        ctx.shared.counters.truncated.fetch_add(1, Ordering::Relaxed);
        truncated = dns::truncated_response(raw, q);
        &truncated[..]
    } else {
        payload
    };
    let mut out = ctx.out.borrow_mut();
    packet::build_udp(resolver, client, payload, &mut out);
    write_tun(ctx, &out);
}

/// Answers a query from here (a block, the cache, a failure). Without an app lookup, at once.
/// With one, the answer waits for it at most [`LOCAL_UID_WAIT`], on its own task so the loop
/// goes on: the app closes its socket once answered, and Android names a socket's app only while
/// it is open, so an answer sent first left most cached and blocked lookups as "Unknown" in the
/// log. A slower lookup is not waited for; the log then takes its UID within [`UID_WAIT`].
#[allow(clippy::too_many_arguments)]
fn answer<W: TunWrite + 'static>(
    ctx: &Rc<Ctx<W>>,
    u: &packet::Udp,
    q: &dns::Query,
    uid: Uid,
    resp: Vec<u8>,
    action: Action,
    why: Option<(String, String)>,
    t0: Instant,
) {
    let h = match uid {
        Uid::Known(uid) => {
            reply(ctx, u.src, u.dst, &resp, u.payload, q);
            ctx.shared.record(&q.name, q.qtype, uid, action, why, micros(t0));
            return;
        }
        Uid::Pending(h) => h,
    };
    let (ctx, src, dst, raw, q) = (ctx.clone(), u.src, u.dst, u.payload[..q.question_end].to_vec(), q.clone());
    tokio::task::spawn_local(async move {
        let mut h = h;
        let early = tokio::time::timeout(LOCAL_UID_WAIT, &mut h).await;
        reply(&ctx, src, dst, &resp, &raw, &q);
        let us = micros(t0);
        let uid = match early {
            Ok(r) => r.unwrap_or(-1),
            Err(_) => Uid::Pending(h).resolve(UID_WAIT).await,
        };
        ctx.shared.record(&q.name, q.qtype, uid, action, why, us);
    });
}

fn handle_packet<W: TunWrite + 'static>(ctx: &Rc<Ctx<W>>, p: &[u8]) {
    let c = &ctx.shared.counters;
    c.packets.fetch_add(1, Ordering::Relaxed);
    match packet::parse(p) {
        packet::Packet::Udp(u) if u.dst.port() == 53 => handle_query(ctx, u),
        packet::Packet::Udp(u) => {
            // DNS-over-QUIC / HTTP/3 to a hijacked resolver: refuse at once (port
            // unreachable) so the app falls back instead of waiting for its timeout.
            let mut out = ctx.out.borrow_mut();
            packet::build_port_unreachable(p, &u, &mut out);
            write_tun(ctx, &out);
            c.rst_sent.fetch_add(1, Ordering::Relaxed);
        }
        packet::Packet::TcpSyn(syn) => {
            // DoT/DoH/TCP-DNS to a hijacked resolver: refuse at once so the app falls back.
            let mut out = ctx.out.borrow_mut();
            packet::build_tcp_rst(&syn, &mut out);
            write_tun(ctx, &out);
            c.rst_sent.fetch_add(1, Ordering::Relaxed);
        }
        _ => {
            c.dropped.fetch_add(1, Ordering::Relaxed);
        }
    }
}

fn handle_query<W: TunWrite + 'static>(ctx: &Rc<Ctx<W>>, u: packet::Udp) {
    let t0 = Instant::now();
    let shared = &ctx.shared;
    let Some(q) = dns::parse_query(u.payload) else {
        shared.counters.dropped.fetch_add(1, Ordering::Relaxed);
        return;
    };
    shared.counters.dns_queries.fetch_add(1, Ordering::Relaxed);
    let cfg = shared.config.load();
    let logging = cfg.log_capacity > 0;
    // The app's UID is asked on the blocking pool, alongside everything else.
    let wanted = logging && cfg.resolve_uids && shared.uid_lookup.get().is_some();
    let uid = match wanted.then(|| LookupSlot::take(&ctx.uid_lookups)).flatten() {
        Some(slot) => {
            let (s, src, dst) = (shared.clone(), u.src, u.dst);
            Uid::Pending(tokio::task::spawn_blocking(move || {
                let _slot = slot;
                s.lookup_uid(17, src, dst)
            }))
        }
        None => Uid::Known(-1),
    };

    let filters = shared.filters.load();
    let hit = filters.check(&q.name);
    if shared.filtering_active(&cfg) && hit.blocked() {
        let resp = dns::blocked_response(u.payload, &q, cfg.block_mode, cfg.blocked_ttl);
        let why = if logging { filters.describe(&q.name, &hit) } else { None };
        answer(ctx, &u, &q, uid, resp, Action::Blocked, why, t0);
        return;
    }
    // IPv4-only answers: an empty answer (no error), so the app asks for and uses the A record.
    if q.qtype == dns::TYPE_AAAA && q.qclass == dns::CLASS_IN && shared.ipv4_only(&cfg) {
        let resp = dns::error_response(u.payload, &q, dns::RCODE_NOERROR);
        answer(ctx, &u, &q, uid, resp, Action::NoIpv6, None, t0);
        return;
    }
    // Rank-based CNAME cloaking check: only a CNAME block strictly outranking the name's own
    // class blocks it (UserAllow skips everything; ImportantAllow beats list blocks including
    // ImportantBlock, while UserBlock beats ImportantAllow and ImportantBlock beats plain Allow).
    let name_class = hit.class;

    let key = Key { name: q.name.as_str().into(), qtype: q.qtype, qclass: q.qclass, do_bit: q.do_bit };
    let cached = shared.cache.lock().get(&key, q.id, cfg.optimistic_cache, crate::clock::boot_ms());
    // A cached answer is checked for CNAME cloaking too (against the rules of now: a rule
    // added later applies at once, and a blocked alias need not be asked upstream again).
    if let Lookup::Fresh(_, Some(cn)) | Lookup::Stale(_, Some(cn)) = &cached
        && name_class != matcher::Class::UserAllow
        && let Some(why) = cname_blocked(shared, &cfg, &cn[..], name_class)
    {
        let resp = dns::blocked_response(u.payload, &q, cfg.block_mode, cfg.blocked_ttl);
        answer(ctx, &u, &q, uid, resp, Action::BlockedCname, if logging { why } else { None }, t0);
        // When the blocked entry is stale, schedule a bounded background refresh so an upstream
        // alias change to a clean target recovers before the optimistic window expires.
        if matches!(cached, Lookup::Stale(..)) {
            let asked_on = shared.answer_generation.load(Ordering::Acquire);
            let ikey = (key.clone(), asked_on);
            let mut inflight = ctx.inflight.borrow_mut();
            if !inflight.contains_key(&ikey) && inflight.len() < MAX_INFLIGHT {
                inflight.insert(ikey, Vec::new());
                tokio::task::spawn_local(forward(ctx.clone(), key, asked_on, u.payload.to_vec()));
            }
        }
        return;
    }
    let asked_on = shared.answer_generation.load(Ordering::Acquire);
    let ikey = (key.clone(), asked_on);
    match cached {
        Lookup::Fresh(r, _) => {
            answer(ctx, &u, &q, uid, r, Action::Cache, None, t0);
            return;
        }
        Lookup::Stale(r, _) => {
            answer(ctx, &u, &q, uid, r, Action::Stale, None, t0);
            // The refresh counts as a name in flight: beyond the limit the old answer is served
            // and not refreshed now (the next query for it tries again).
            let mut inflight = ctx.inflight.borrow_mut();
            if !inflight.contains_key(&ikey) && inflight.len() < MAX_INFLIGHT {
                inflight.insert(ikey, Vec::new());
                tokio::task::spawn_local(forward(ctx.clone(), key, asked_on, u.payload.to_vec()));
            }
            return;
        }
        Lookup::Miss => {}
    }

    let mut inflight = ctx.inflight.borrow_mut();
    let waiting = inflight.get(&ikey).map(Vec::len);
    if let Some(n) = waiting
        && n < MAX_WAITERS
    {
        inflight.get_mut(&ikey).expect("in flight").push(Pending::new(&u, q, uid, t0));
        shared.counters.coalesced.fetch_add(1, Ordering::Relaxed);
        return;
    }
    // Too many apps on one name, or on names at once: failed at once, not queued.
    if waiting.is_some() || inflight.len() >= MAX_INFLIGHT {
        drop(inflight);
        shared.counters.overload.fetch_add(1, Ordering::Relaxed);
        let r = dns::error_response(u.payload, &q, dns::RCODE_SERVFAIL);
        answer(ctx, &u, &q, uid, r, Action::Failed, None, t0);
        return;
    }
    inflight.insert(ikey, vec![Pending::new(&u, q, uid, t0)]);
    drop(inflight);
    tokio::task::spawn_local(forward(ctx.clone(), key, asked_on, u.payload.to_vec()));
}

/// The rule that blocks a name in a CNAME chain (CNAME cloaking: a first-party name that
/// aliases a blocked tracker) when that check is on and the alias's block strictly outranks
/// `name_class`. Some(None): blocked, no description.
fn cname_blocked<S: AsRef<str>>(shared: &Shared, cfg: &crate::Config, cnames: &[S], name_class: matcher::Class) -> Option<Option<(String, String)>> {
    if cnames.is_empty() || !cfg.cname_check || !shared.filtering_active(cfg) || name_class == matcher::Class::UserAllow {
        return None;
    }
    let filters = shared.filters.load();
    cnames.iter().find_map(|c| {
        let c = c.as_ref();
        let hit = filters.check(c);
        (hit.blocked() && hit.class > name_class).then(|| filters.describe(c, &hit).map(|(r, l)| (format!("{r} via CNAME {c}"), l)))
    })
}

async fn forward<W: TunWrite>(ctx: Rc<Ctx<W>>, key: Key, asked_on: u64, raw: Vec<u8>) {
    let shared = ctx.shared.clone();
    let t_fwd = Instant::now();
    let ikey = (key.clone(), asked_on);
    // One upstream query per name for both paths: a lookup the HTTPS filter has in flight for
    // this name is joined, and one made here is joined by it.
    // `kept`: the answer's facts, when it was kept (cached, noted) before the lookups that joined
    // this one were released.
    let (result, kept) = match crate::resolve::coalesce(&shared, &key, asked_on) {
        crate::resolve::Coalesce::Wait(rx) => (
            match rx.await {
                Ok(Ok(r)) => Ok(r),
                Ok(Err(e)) => Err(std::io::Error::other(e)),
                Err(_) => Err(std::io::Error::other("lookup abandoned")),
            },
            None,
        ),
        crate::resolve::Coalesce::Lead(mut lead) => {
            // Waited for: an app's query (a background refresh has none) or a joined lookup.
            let waited = || ctx.inflight.borrow().get(&ikey).is_some_and(|w| !w.is_empty()) || lead.joined();
            let r = shared.upstream_exchange(&raw, waited).await;
            // Kept before `lead` goes (its drop releases the HTTPS filter's lookups that joined,
            // on another thread): one that asks again at once finds the answer in the cache and
            // its name known to the rebinding guard, instead of asking upstream a second time.
            let kept = match &r {
                Ok(resp) if !matches!(dns::rcode_of(resp), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED) => dns::inspect(resp),
                _ => None,
            };
            if let (Ok(resp), Some(info)) = (&r, &kept) {
                shared.keep_answer(asked_on, &key, resp, info);
            }
            lead.done(&r);
            (r, kept)
        }
        crate::resolve::Coalesce::Overload => {
            shared.counters.overload.fetch_add(1, Ordering::Relaxed);
            (Err(std::io::Error::other("too many lookups in flight")), None)
        }
    };
    let waiters = ctx.inflight.borrow_mut().remove(&ikey).unwrap_or_default();
    let cfg = shared.config.load();

    // An upstream that could not answer (an error, or its SERVFAIL/REFUSED) is covered by an
    // expired answer where there is one: the app keeps working while the resolver recovers.
    // Without one, a SERVFAIL from upstream is passed on as it is.
    let failed = match &result {
        Err(e) => Some(e.to_string()),
        Ok(r) if matches!(dns::rcode_of(r), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED) => Some(format!("upstream answered rcode {}", dns::rcode_of(r))),
        Ok(_) => None,
    };
    if let Some(why) = failed {
        // A background refresh of an answer the client already got (stale): nobody waits,
        // and the old answer stays in the cache. Not a failure anyone saw.
        if waiters.is_empty() {
            log::debug!("refresh of {} failed: {why}", key.name);
            return;
        }
        shared.counters.upstream_errors.fetch_add(1, Ordering::Relaxed);
        let now = crate::clock::boot_ms();
        let mut stale = false;
        // The old answer's CNAME chain is checked as on every cache hit (by rule rank).
        let name_class = shared.filters.load().check(&key.name).class;
        let done = answer_all(&ctx, waiters, |w| {
            let old = shared.cache.lock().get_stale_any(&key, w.q.id, FAILURE_STALE_MAX, now);
            match (old, &result) {
                (Some((_, Some(cn))), _)
                    if name_class != matcher::Class::UserAllow
                        && let Some(why) = cname_blocked(&shared, &cfg, &cn[..], name_class) =>
                {
                    (dns::blocked_response(&w.raw, &w.q, cfg.block_mode, cfg.blocked_ttl), Action::BlockedCname, why)
                }
                (Some((r, _)), _) => {
                    stale = true;
                    (r, Action::Stale, None)
                }
                (None, Ok(server_said)) => {
                    let mut r = server_said.clone();
                    dns::set_id(&mut r, w.q.id);
                    (r, Action::Failed, None)
                }
                (None, Err(_)) => (dns::error_response(&w.raw, &w.q, dns::RCODE_SERVFAIL), Action::Failed, None),
            }
        });
        let kind = if stale { Kind::DnsStaleServed } else { Kind::DnsFailed };
        shared.dns_failure(kind, &key.name, t_fwd.elapsed().as_millis() as u32, &why);
        // Refused at once by us (the encrypted resolver's dial failed moments ago): no wait for
        // any resolver, like a failure without a network.
        let refused_here = why.contains(crate::upstream::DIAL_FAILED_RECENTLY);
        record_all(&shared, done, !shared.offline() && !refused_here).await;
        return;
    }
    let Ok(resp) = result else { return };
    // The leader already called `keep_answer` under its own `asked_on` before releasing waiters;
    // a waiter only inspects `resp` for the CNAME check and never re-caches under a newer
    // generation.
    let info = kept.or_else(|| dns::inspect(&resp));

    // CNAME cloaking: a first-party name that aliases to a blocked tracker of strictly higher
    // rule class than `name_class`.
    let name_class = shared.filters.load().check(&key.name).class;
    if let Some(info) = &info
        && name_class != matcher::Class::UserAllow
        && let Some(why) = cname_blocked(&shared, &cfg, &info.cnames[..], name_class)
    {
        let done = answer_all(&ctx, waiters, |w| (dns::blocked_response(&w.raw, &w.q, cfg.block_mode, cfg.blocked_ttl), Action::BlockedCname, why.clone()));
        record_all(&shared, done, true).await;
        return;
    }
    let done = answer_all(&ctx, waiters, |w| {
        let mut r = resp.clone();
        dns::set_id(&mut r, w.q.id);
        (r, Action::Upstream, None)
    });
    record_all(&shared, done, true).await;
}

/// What an answered waiter still has to record once its app is known.
struct Answered {
    uid: Uid,
    name: String,
    qtype: u16,
    action: Action,
    why: Option<(String, String)>,
    micros: u32,
}

/// Replies to every app waiting on one upstream answer at once; their apps are looked up
/// afterwards, for the log only (a reply after each app's lookup in turn, up to 0.5 s each,
/// would leave the fifth app of a burst up to 2 s late). The lookups
/// started when the queries arrived, so they are almost always done by now.
fn answer_all<W: TunWrite>(ctx: &Ctx<W>, waiters: Vec<Pending>, mut f: impl FnMut(&Pending) -> (Vec<u8>, Action, Option<(String, String)>)) -> Vec<Answered> {
    waiters
        .into_iter()
        .map(|w| {
            let (r, action, why) = f(&w);
            reply(ctx, w.client, w.resolver, &r, &w.raw, &w.q);
            Answered { micros: micros(w.t0), uid: w.uid, name: w.q.name, qtype: w.q.qtype, action, why }
        })
        .collect()
}

/// Records answered waiters, all within one shared [`UID_WAIT`] (not one each).
/// `waited`: their wait was the resolver's (see [`stats::Stats::add_from`]); not for a failure
/// without a network, which fails at once and says nothing about any resolver.
async fn record_all(shared: &Shared, done: Vec<Answered>, waited: bool) {
    let deadline = tokio::time::Instant::now() + UID_WAIT;
    for a in done {
        let uid = a.uid.resolve(deadline.saturating_duration_since(tokio::time::Instant::now())).await;
        if waited {
            shared.record_waited(&a.name, a.qtype, uid, a.action, a.why, a.micros);
        } else {
            shared.record(&a.name, a.qtype, uid, a.action, a.why, a.micros);
        }
    }
}

#[cfg(test)]
mod tests {
    //! The TUN loop off the device: packets go in through a channel, answers come out
    //! into a list, upstream is a local UDP server.
    use super::*;
    use crate::Config;
    use matcher::{Filters, Source, Table};
    use std::net::IpAddr;
    use std::sync::atomic::AtomicUsize;
    use std::time::Duration;
    use tokio::net::UdpSocket;
    use tokio::sync::mpsc;

    struct ChanReader(mpsc::UnboundedReceiver<Vec<u8>>);

    impl TunRead for ChanReader {
        async fn read_batch(&mut self, _buf: &mut [u8], f: &mut dyn FnMut(&[u8])) -> io::Result<bool> {
            let Some(p) = self.0.recv().await else { return Ok(false) };
            f(&p);
            while let Ok(p) = self.0.try_recv() {
                f(&p);
            }
            Ok(true)
        }
    }

    #[derive(Clone, Default)]
    struct VecWriter(Rc<RefCell<Vec<Vec<u8>>>>);

    impl TunWrite for VecWriter {
        fn write(&self, bytes: &[u8]) -> bool {
            self.0.borrow_mut().push(bytes.to_vec());
            true
        }
    }

    const CLIENT: &str = "10.111.222.2:40000";
    const RESOLVER: &str = "10.111.222.1:53";

    fn query_packet(id: u16, name: &str, port: u16) -> Vec<u8> {
        let mut out = Vec::new();
        let to = SocketAddr::new(RESOLVER.parse::<SocketAddr>().unwrap().ip(), port);
        packet::build_udp(CLIENT.parse().unwrap(), to, &dns::build_query(id, name, dns::TYPE_A), &mut out);
        out
    }

    /// The DNS payload of an answer the loop wrote (None: not a UDP packet to the client).
    fn answer(p: &[u8]) -> Option<Vec<u8>> {
        match packet::parse(p) {
            packet::Packet::Udp(u) if u.dst == CLIENT.parse().unwrap() && u.src == RESOLVER.parse().unwrap() => Some(u.payload.to_vec()),
            _ => None,
        }
    }

    /// A resolver answering A 1.2.3.4 (TTL 300) after `delay_ms`, counting the queries it got.
    async fn fake_resolver(delay_ms: u64) -> (SocketAddr, Arc<AtomicUsize>) {
        fake_resolver_with(delay_ms, [1, 2, 3, 4]).await
    }

    /// [`fake_resolver`] answering `answer`.
    async fn fake_resolver_with(delay_ms: u64, answer: [u8; 4]) -> (SocketAddr, Arc<AtomicUsize>) {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        let hits = Arc::new(AtomicUsize::new(0));
        let h = hits.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                h.fetch_add(1, Ordering::SeqCst);
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&answer);
                let s = server.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    s.send_to(&r, from).await.unwrap();
                });
            }
        });
        (addr, hits)
    }

    fn shared_with(upstream: SocketAddr) -> Arc<Shared> {
        let shared = Shared::new(Config { resolve_uids: false, ..Config::default() });
        let (bytes, _) = matcher::compile(&[Source { name: "test", text: "||ads.test^\n", user: false, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(bytes).unwrap(), user: Table::empty() });
        shared.set_network(vec![upstream], true, false, 1);
        shared
    }

    async fn wait_for(out: &VecWriter, n: usize) {
        for _ in 0..300 {
            if out.0.borrow().len() >= n {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("expected {n} packets, got {}", out.0.borrow().len());
    }

    /// Blocked names are answered locally, misses go upstream once even when asked twice at
    /// the same time, the answer is cached, other UDP is refused, and the loop ends when the
    /// device does.
    #[tokio::test]
    async fn tun_loop_blocks_forwards_coalesces_and_caches() {
        let (up, hits) = fake_resolver(150).await;
        let shared = shared_with(up);
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        let loop_ = local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), stop));
        local
            .run_until(async {
                tx.send(query_packet(1, "ads.test", 53)).unwrap();
                tx.send(query_packet(2, "www.ads.test", 53)).unwrap();
                wait_for(&out, 2).await;
                for (i, p) in out.0.borrow().iter().enumerate() {
                    let r = answer(p).expect("an answer");
                    assert_eq!(dns::id_of(&r), i as u16 + 1);
                    assert_eq!(dns::inspect(&r).unwrap().addrs, vec!["0.0.0.0".parse::<IpAddr>().unwrap()]);
                }
                assert_eq!(hits.load(Ordering::SeqCst), 0, "blocked names never go upstream");

                tx.send(query_packet(3, "example.test", 53)).unwrap();
                tx.send(query_packet(4, "example.test", 53)).unwrap();
                wait_for(&out, 4).await;
                let ids: Vec<u16> = out.0.borrow()[2..].iter().map(|p| dns::id_of(&answer(p).unwrap())).collect();
                assert_eq!(ids, [3, 4], "each waiter gets its own id");
                assert_eq!(hits.load(Ordering::SeqCst), 1, "two identical queries in flight: one upstream query");
                assert_eq!(shared.counters.coalesced.load(Ordering::Relaxed), 1);

                tx.send(query_packet(5, "example.test", 53)).unwrap();
                wait_for(&out, 5).await;
                let r = answer(&out.0.borrow()[4]).unwrap();
                assert_eq!(dns::inspect(&r).unwrap().addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
                assert_eq!(hits.load(Ordering::SeqCst), 1, "served from the cache");

                // DNS over QUIC to the hijacked resolver: an ICMP error, not a UDP answer.
                tx.send(query_packet(6, "example.test", 853)).unwrap();
                wait_for(&out, 6).await;
                assert!(answer(&out.0.borrow()[5]).is_none());
                assert_eq!(shared.counters.rst_sent.load(Ordering::Relaxed), 1);
                drop(tx);
            })
            .await;
        tokio::time::timeout(Duration::from_secs(2), local.run_until(loop_)).await.expect("loop ends with the device").unwrap().unwrap();
    }

    /// Runs the loop with `send` feeding it packets; returns once `n` answers came out.
    async fn run_loop(shared: Arc<Shared>, packets: Vec<Vec<u8>>, n: usize) -> Vec<Vec<u8>> {
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        local.spawn_local(serve(shared, ChanReader(rx), out.clone(), stop.clone()));
        local
            .run_until(async {
                for p in packets {
                    tx.send(p).unwrap();
                    tokio::time::sleep(Duration::from_millis(5)).await;
                }
                wait_for(&out, n).await;
            })
            .await;
        stop.notify_one();
        out.0.borrow().iter().filter_map(|p| answer(p)).collect()
    }

    /// A query packet to `RESOLVER` whose DNS payload is padded with zeros up to `pad` bytes.
    fn padded_packet(id: u16, name: &str, pad: usize) -> Vec<u8> {
        let mut dns = dns::build_query(id, name, dns::TYPE_A);
        dns.resize(pad, 0);
        let mut out = Vec::new();
        packet::build_udp(CLIENT.parse().unwrap(), RESOLVER.parse().unwrap(), &dns, &mut out);
        out
    }

    /// One read hands over at most [`READ_BATCH`] packets, whatever is waiting: the reader
    /// then returns so the loop gets its turn. Nothing waiting, and the end of the file, are
    /// told apart from a full batch.
    #[test]
    fn a_read_batch_is_bounded() {
        let mut buf = vec![0u8; 2048];
        let mut seen = 0usize;
        // Packets keep coming; only a runaway reader would see the queue run dry.
        let mut queued = 10_000;
        let mut endless = |b: &mut [u8]| {
            if queued == 0 {
                return Err(io::ErrorKind::WouldBlock.into());
            }
            queued -= 1;
            b[..4].copy_from_slice(b"pkt!");
            Ok(4)
        };
        let end = drain(READ_BATCH, &mut buf, &mut endless, &mut |_| seen += 1).unwrap();
        assert_eq!((end, seen), (Drained::More, READ_BATCH), "a flood was read without stopping");

        let mut left = 10;
        let mut finite = |b: &mut [u8]| {
            if left == 0 {
                return Err(io::ErrorKind::WouldBlock.into());
            }
            left -= 1;
            b[0] = 1;
            Ok(1)
        };
        let mut seen = 0usize;
        assert_eq!(drain(READ_BATCH, &mut buf, &mut finite, &mut |_| seen += 1).unwrap(), Drained::Empty);
        assert_eq!(seen, 10);

        let mut once = true;
        let mut then_eof = |b: &mut [u8]| {
            if std::mem::take(&mut once) {
                b[0] = 1;
                return Ok(1);
            }
            Ok(0)
        };
        assert_eq!(drain(READ_BATCH, &mut buf, &mut then_eof, &mut |_| {}).unwrap(), Drained::Eof);

        let mut interrupted = true;
        let mut retry = |b: &mut [u8]| {
            if std::mem::take(&mut interrupted) {
                return Err(io::ErrorKind::Interrupted.into());
            }
            b[0] = 1;
            Ok(1)
        };
        let mut seen = 0usize;
        assert_eq!(drain(2, &mut buf, &mut retry, &mut |_| seen += 1).unwrap(), Drained::More);
        assert_eq!(seen, 2, "an interrupted read counted against the budget");
    }

    /// An app waiting on a query in flight keeps what its answer needs: the packet up to the end
    /// of its question, not the whole padded datagram.
    #[test]
    fn a_waiter_keeps_only_its_question() {
        let p = padded_packet(7, "pad.test", 8000);
        let packet::Packet::Udp(u) = packet::parse(&p) else { panic!("not a UDP packet") };
        let q = dns::parse_query(u.payload).unwrap();
        let w = Pending::new(&u, q.clone(), Uid::Known(-1), Instant::now());
        assert!(u.payload.len() >= 8000);
        assert_eq!(w.raw.len(), q.question_end, "the whole {}-byte payload was kept", w.raw.len());
        // The answers made from it do not need more.
        let blocked = dns::blocked_response(&w.raw, &q, dns::BlockMode::NullIp, 60);
        assert_eq!(dns::inspect(&blocked).unwrap().addrs, vec!["0.0.0.0".parse::<IpAddr>().unwrap()]);
        assert_eq!(dns::rcode_of(&dns::error_response(&w.raw, &q, dns::RCODE_SERVFAIL)), dns::RCODE_SERVFAIL);
        assert!(dns::truncated_response(&w.raw, &q)[2] & 0x02 != 0);
    }

    /// Endless queries, as fast as the loop takes them, with one unrelated query among them.
    struct FloodReader {
        flood: Vec<u8>,
        other: Vec<u8>,
        sent: usize,
        quit: Arc<std::sync::atomic::AtomicBool>,
    }

    impl TunRead for FloodReader {
        async fn read_batch(&mut self, buf: &mut [u8], f: &mut dyn FnMut(&[u8])) -> io::Result<bool> {
            if self.quit.load(Ordering::SeqCst) {
                return Ok(false);
            }
            let mut feed = |b: &mut [u8]| {
                if self.quit.load(Ordering::SeqCst) {
                    return Err(io::ErrorKind::WouldBlock.into());
                }
                self.sent += 1;
                let p = if self.sent == 2000 { &self.other } else { &self.flood };
                b[..p.len()].copy_from_slice(p);
                Ok(p.len())
            };
            drain(READ_BATCH, buf, &mut feed, f)?;
            Ok(true)
        }
    }

    /// Notes the answer to the unrelated query (id 0xBEEF).
    struct NoteWriter(Arc<std::sync::atomic::AtomicBool>);

    impl TunWrite for NoteWriter {
        fn write(&self, bytes: &[u8]) -> bool {
            if let packet::Packet::Udp(u) = packet::parse(bytes)
                && dns::id_of(u.payload) == 0xBEEF
            {
                self.0.store(true, Ordering::SeqCst);
            }
            true
        }
    }

    /// A flood of padded queries for one uncached name, faster than the loop reads them: the
    /// loop still runs the forwards and answers (an unrelated query is answered while the flood
    /// goes on), a stop request is honoured within a second, and the apps waiting on the name
    /// stay capped, the rest getting SERVFAIL.
    #[tokio::test]
    async fn a_query_flood_does_not_starve_the_loop() {
        struct Quit(Arc<std::sync::atomic::AtomicBool>);
        impl Drop for Quit {
            fn drop(&mut self) {
                self.0.store(true, Ordering::SeqCst);
            }
        }
        let (up, _) = fake_resolver(100).await;
        let shared = shared_with(up);
        let stop = Arc::new(Notify::new());
        let quit = Quit(Arc::new(std::sync::atomic::AtomicBool::new(false)));
        let answered = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let engine = {
            let (shared, stop, quit, answered) = (shared.clone(), stop.clone(), quit.0.clone(), answered.clone());
            std::thread::spawn(move || {
                let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
                let local = tokio::task::LocalSet::new();
                let reader = FloodReader { flood: padded_packet(1, "flood.test", 4000), other: query_packet(0xBEEF, "other.test", 53), sent: 0, quit };
                let r = local.block_on(&rt, serve(shared, reader, NoteWriter(answered), stop));
                let _ = done_tx.send(r.is_ok());
            })
        };
        let t0 = Instant::now();
        while !answered.load(Ordering::SeqCst) && t0.elapsed() < Duration::from_secs(3) {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        let answered_in_flood = answered.load(Ordering::SeqCst);
        stop.notify_one();
        let stopped = done_rx.recv_timeout(Duration::from_secs(1));
        drop(quit);
        assert!(answered_in_flood, "an unrelated query was not answered while the flood went on");
        assert_eq!(stopped, Ok(true), "the stop request was not honoured within a second");
        engine.join().unwrap();
        let coalesced = shared.counters.coalesced.load(Ordering::Relaxed);
        assert!(coalesced < MAX_WAITERS as u64, "{coalesced} apps waited on one name");
        assert!(shared.counters.overload.load(Ordering::Relaxed) > 0, "the waiters beyond the cap were not refused");
    }

    /// Background refreshes of expired answers count against the same limit on names asked
    /// upstream at once as the lookups apps wait for: a burst of expired names does not open a
    /// socket (and a 64 KB buffer) each, beyond it. The expired answers are served all the same.
    #[tokio::test]
    async fn stale_refreshes_stay_under_the_inflight_limit() {
        let (up, hits) = fake_resolver(2000).await;
        let shared = shared_with(up);
        let n = MAX_INFLIGHT + 100;
        for i in 0..n {
            cache_answer(&shared, &format!("n{i}.test"), 1);
        }
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                for i in 0..n {
                    tx.send(query_packet(i as u16 + 1, &format!("n{i}.test"), 53)).unwrap();
                }
                wait_for(&out, n).await;
                // Wait until the allowed refreshes have reached the resolver, then give any
                // stray ones a moment to show up.
                for _ in 0..40 {
                    if hits.load(Ordering::SeqCst) >= MAX_INFLIGHT {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
                tokio::time::sleep(Duration::from_millis(150)).await;
            })
            .await;
        for p in out.0.borrow().iter() {
            let r = answer(p).expect("an answer");
            assert_eq!(dns::inspect(&r).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()], "the expired answer");
        }
        let asked = hits.load(Ordering::SeqCst);
        assert_eq!(asked, MAX_INFLIGHT, "{asked} refreshes in flight at once, expected {MAX_INFLIGHT}");
    }

    /// A lookup of the HTTPS filter that joined an app's query is released only once the answer
    /// is kept: it runs on another thread, and asking again at once must find the answer in the
    /// cache (here the cache is held shut: the answer cannot be kept, so nobody is released yet).
    #[tokio::test]
    #[allow(clippy::await_holding_lock)]
    async fn a_joined_lookup_is_released_after_the_answer_is_kept() {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let up = server.local_addr().unwrap();
        let asked = Arc::new(Notify::new());
        let go = Arc::new(Notify::new());
        {
            let (server, asked, go) = (server.clone(), asked.clone(), go.clone());
            tokio::spawn(async move {
                let mut buf = [0u8; 512];
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                asked.notify_one();
                go.notified().await;
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[203, 0, 113, 7]);
                server.send_to(&r, from).await.unwrap();
            });
        }
        let shared = shared_with(up);
        // The loop on its own thread, as in the app: the HTTPS filter's runtime is another.
        let (tx, rx) = mpsc::unbounded_channel();
        let stop = Arc::new(Notify::new());
        let engine = {
            let (shared, stop) = (shared.clone(), stop.clone());
            std::thread::spawn(move || {
                let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
                let local = tokio::task::LocalSet::new();
                local.block_on(&rt, serve(shared, ChanReader(rx), VecWriter::default(), stop)).unwrap();
            })
        };
        tx.send(query_packet(1, "both.test", 53)).unwrap();
        // The resolver has the query: the app's lookup leads, and the filter's joins it.
        asked.notified().await;
        let key = Key { name: "both.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        let answer_gen = shared.answer_generation.load(Ordering::Acquire);
        let crate::resolve::Coalesce::Wait(mut joined) = crate::resolve::coalesce(&shared, &key, answer_gen) else {
            panic!("the app's lookup was not in flight")
        };
        let shut = shared.cache.lock();
        go.notify_one();
        let early = tokio::time::timeout(Duration::from_millis(300), &mut joined).await;
        assert!(early.is_err(), "released before the answer was kept");
        drop(shut);
        assert!(joined.await.unwrap().is_ok());
        assert!(shared.cache.lock().ttl_of(&key).is_some(), "released, but the answer is not in the cache");
        assert!(shared.saw_public_recently("both.test"), "released, but the rebinding guard does not know the name");
        stop.notify_one();
        drop(tx);
        engine.join().unwrap();
    }

    /// Apps waiting on one upstream answer all get it when it arrives, even while their app
    /// lookups queue up behind each other (a busy system server); the log still names them.
    #[tokio::test]
    async fn coalesced_answers_do_not_wait_for_app_lookups() {
        let (up, _) = fake_resolver(50).await;
        let shared = Shared::new(Config { resolve_uids: true, ..Config::default() });
        shared.set_network(vec![up], true, false, 1);
        let busy = Arc::new(parking_lot::Mutex::new(()));
        let _ = shared.uid_lookup.set(Box::new(move |_, _, _| {
            let _g = busy.lock();
            std::thread::sleep(Duration::from_millis(300));
            10_123
        }));
        let t0 = Instant::now();
        let got = run_loop(shared.clone(), (1..=3).map(|i| query_packet(i, "same.test", 53)).collect(), 3).await;
        let took = t0.elapsed();
        assert_eq!(got.len(), 3);
        assert!(took < Duration::from_millis(280), "answers waited for the app lookups: {took:?}");
    }

    /// A slow app lookup holds a blocked answer back only [`LOCAL_UID_WAIT`]; the log then still
    /// names the app, and the answer's recorded time is its own, not the lookup's.
    #[tokio::test]
    async fn local_answers_do_not_wait_for_a_slow_app_lookup() {
        let (up, _) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: true, ..Config::default() });
        let (bytes, _) = matcher::compile(&[Source { name: "test", text: "||ads.test^\n", user: false, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(bytes).unwrap(), user: Table::empty() });
        shared.set_network(vec![up], true, false, 1);
        let _ = shared.uid_lookup.set(Box::new(|_, _, _| {
            std::thread::sleep(Duration::from_millis(100));
            10_123
        }));
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                tx.send(query_packet(1, "ads.test", 53)).unwrap();
                wait_for(&out, 1).await;
                assert_eq!(dns::inspect(&answer(&out.0.borrow()[0]).unwrap()).unwrap().addrs, vec!["0.0.0.0".parse::<IpAddr>().unwrap()]);
                // The log's record, after the app lookup.
                tokio::time::sleep(Duration::from_millis(300)).await;
            })
            .await;
        let s = shared.stats.lock();
        // 5 ms of waiting, plus the timer's resolution on a desktop OS (up to ~16 ms on Windows).
        assert!(s.local_latency.percentile(0.99) < 40_000, "the answer waited: {} µs", s.local_latency.percentile(0.99));
        assert!(s.apps.contains_key(&10_123), "the app was not named");
    }

    /// A burst of lookups while Android is slow to name their apps: the app lookups queued at once
    /// stay bounded (each was queued, and ran later, with no limit) and every answer still goes out.
    #[tokio::test]
    async fn app_lookups_stay_bounded_in_a_burst() {
        let (up, _) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: true, ..Config::default() });
        let (bytes, _) = matcher::compile(&[Source { name: "test", text: "||ads.test^\n", user: false, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(bytes).unwrap(), user: Table::empty() });
        shared.set_network(vec![up], true, false, 1);
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c = calls.clone();
        let _ = shared.uid_lookup.set(Box::new(move |_, _, _| {
            c.fetch_add(1, Ordering::SeqCst);
            std::thread::sleep(Duration::from_millis(50));
            10_123
        }));
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                for id in 0..200u16 {
                    tx.send(query_packet(id, "ads.test", 53)).unwrap();
                }
                wait_for(&out, 200).await;
                tokio::time::sleep(Duration::from_millis(1500)).await;
            })
            .await;
        let n = calls.load(Ordering::SeqCst);
        assert!(n <= MAX_UID_LOOKUPS + 8, "{n} app lookups for one burst");
    }

    /// Writes like [`VecWriter`] and notes that an answer went out.
    #[derive(Clone, Default)]
    struct FlagWriter(VecWriter, Arc<std::sync::atomic::AtomicBool>);

    impl TunWrite for FlagWriter {
        fn write(&self, bytes: &[u8]) -> bool {
            self.1.store(true, Ordering::SeqCst);
            self.0.write(bytes)
        }
    }

    /// Android names a socket's app only while the socket is open, and an app closes it once
    /// answered: a cached or blocked answer still names its app when the lookup is quick.
    #[tokio::test]
    async fn local_answers_name_an_app_that_closes_its_socket_once_answered() {
        let (up, _) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: true, ..Config::default() });
        let (bytes, _) = matcher::compile(&[Source { name: "test", text: "||ads.test^\n", user: false, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(bytes).unwrap(), user: Table::empty() });
        shared.set_network(vec![up], true, false, 1);
        let out = FlagWriter::default();
        let answered = out.1.clone();
        let _ = shared.uid_lookup.set(Box::new(move |_, _, _| {
            std::thread::sleep(Duration::from_millis(1));
            if answered.load(Ordering::SeqCst) { -1 } else { 10_123 }
        }));
        let (tx, rx) = mpsc::unbounded_channel();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                tx.send(query_packet(1, "ads.test", 53)).unwrap();
                wait_for(&out.0, 1).await;
                tokio::time::sleep(Duration::from_millis(100)).await;
            })
            .await;
        let s = shared.stats.lock();
        assert!(s.apps.contains_key(&10_123), "the app was not named: {:?}", s.apps.keys().collect::<Vec<_>>());
    }

    /// A slow answer nobody waited for (the background refresh of an answer the app already got)
    /// is not recorded as a slow lookup; one an app waited for is.
    #[tokio::test]
    async fn only_waited_lookups_count_as_slow() {
        let (up, hits) = fake_resolver(1100).await;
        let shared = shared_with(up);
        cache_answer(&shared, "bg.test", 1);
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                tx.send(query_packet(1, "bg.test", 53)).unwrap();
                wait_for(&out, 1).await;
                assert_eq!(dns::inspect(&answer(&out.0.borrow()[0]).unwrap()).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()]);
                let (key, t0) = (Key { name: "bg.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false }, Instant::now());
                while shared.cache.lock().age_ms_of(&key, crate::clock::boot_ms()).unwrap() > 1000 && t0.elapsed() < Duration::from_secs(3) {
                    tokio::time::sleep(Duration::from_millis(20)).await;
                }
                assert!(hits.load(Ordering::SeqCst) >= 1, "refreshed (asked again after a second)");
                assert_eq!(shared.health_json(10)["counts"]["dns_slow"].as_u64().unwrap_or(0), 0, "a refresh nobody waited for");
                tx.send(query_packet(2, "new.test", 53)).unwrap();
                wait_for(&out, 2).await;
            })
            .await;
        assert_eq!(shared.health_json(10)["counts"]["dns_slow"].as_u64(), Some(1), "the app waited");
    }

    /// A query in flight when the phone moves to another network is asked there at once, not
    /// after the old resolver's whole budget (3.5 s).
    #[tokio::test]
    async fn query_in_flight_moves_with_the_network() {
        let dead = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let (live, hits) = fake_resolver(0).await;
        let shared = shared_with(dead.local_addr().unwrap());
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                let t0 = Instant::now();
                tx.send(query_packet(7, "moving.test", 53)).unwrap();
                tokio::time::sleep(Duration::from_millis(100)).await;
                shared.set_network(vec![live], true, false, 2);
                wait_for(&out, 1).await;
                let r = answer(&out.0.borrow()[0]).unwrap();
                assert_eq!(dns::inspect(&r).unwrap().addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
                assert!(t0.elapsed() < Duration::from_millis(600), "{:?}", t0.elapsed());
                assert_eq!(hits.load(Ordering::SeqCst), 1);
                assert_eq!(shared.counters.dns_requeried.load(Ordering::Relaxed), 1);
            })
            .await;
        drop(dead);
    }

    /// With an encrypted resolver chosen (here one that cannot be reached), names under the
    /// network's search domain and private reverse names still get the network's answer at
    /// once, through the TUN loop and the proxy's path; other names still go to the encrypted one.
    #[tokio::test]
    async fn network_names_go_to_the_network_resolver() {
        let (up, hits) = fake_resolver_with(0, [10, 1, 2, 3]).await;
        let doh = crate::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network_info("Wi-Fi campus.test", vec!["campus.test".into()]);
        shared.set_network(vec![up], true, false, 1);
        let t0 = Instant::now();
        let got = run_loop(shared.clone(), vec![query_packet(1, "lms.campus.test", 53), query_packet(2, "5.1.168.192.in-addr.arpa", 53)], 2).await;
        assert_eq!(got.len(), 2);
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["10.1.2.3".parse::<IpAddr>().unwrap()]);
        assert!(t0.elapsed() < Duration::from_secs(1), "{:?}", t0.elapsed());
        assert_eq!(hits.load(Ordering::SeqCst), 2);
        let r = crate::resolve_with(&shared, "moodle.campus.test", false).await.unwrap();
        assert_eq!(r.addrs, vec!["10.1.2.3".parse::<IpAddr>().unwrap()]);
        assert_eq!(hits.load(Ordering::SeqCst), 3);
        // Another name: the encrypted resolver (unreachable here), never the network's.
        let s = shared.clone();
        let other = tokio::spawn(async move { crate::resolve_with(&s, "www.example.test", false).await });
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert_eq!(hits.load(Ordering::SeqCst), 3);
        other.abort();
        assert_eq!(shared.counters.network_names.load(Ordering::Relaxed), 3);
        let d: serde_json::Value = serde_json::from_str(&shared.diagnostics_json()).unwrap();
        assert_eq!(d["upstream"], "doh dns.test");
        assert!(d["upstream_latency"]["p99_us"].as_u64().unwrap() > 0, "{d}");
    }

    /// With an encrypted resolver, a campus name answered publicly at home and still cached is
    /// asked of the campus network's resolver once the phone joins that network.
    #[tokio::test]
    async fn network_names_cached_elsewhere_are_asked_again() {
        let (up, hits) = fake_resolver_with(0, [10, 1, 2, 3]).await;
        let doh = crate::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network_info("Wi-Fi home", vec![]);
        shared.set_network(vec![up], true, false, 1);
        cache_answer(&shared, "lms.campus.test", 300);
        shared.set_network_info("Wi-Fi campus.test", vec!["campus.test".into()]);
        shared.set_network(vec![up], true, false, 2);
        let got = crate::resolve_with(&shared, "lms.campus.test", false).await.unwrap();
        assert_eq!(got.addrs, vec!["10.1.2.3".parse::<IpAddr>().unwrap()]);
        assert_eq!(hits.load(Ordering::SeqCst), 1);
    }

    /// The network answering one of its search-domain names with a public
    /// address could be forging a public name, so the encrypted resolver's answer wins; a local
    /// address stays the network's (the encrypted resolver is not asked), and so does a public
    /// one the encrypted resolver has no answer for.
    #[tokio::test]
    async fn a_public_answer_for_a_network_name_is_checked_with_the_encrypted_resolver() {
        let a = |s: &str| vec![s.parse::<IpAddr>().unwrap()];
        for (net_addr, doh_addr, want, doh_asked) in
            [([6, 6, 6, 6], Some([1, 2, 3, 4]), "1.2.3.4", 1), ([10, 1, 2, 3], Some([1, 2, 3, 4]), "10.1.2.3", 0), ([6, 6, 6, 6], None, "6.6.6.6", 1)]
        {
            let (net, net_hits) = fake_resolver_with(0, net_addr).await;
            let (doh, doh_hits) = crate::upstream::testing::doh_answering(doh_addr).await;
            let shared = Shared::new(Config { resolve_uids: false, ..Config::default() });
            shared.upstream.store(Arc::new(doh));
            shared.set_network_info("Wi-Fi", vec!["example.test".into()]);
            shared.set_network(vec![net], true, false, 1);
            let r = crate::resolve_with(&shared, "www.example.test", false).await.unwrap();
            assert_eq!(r.addrs, a(want), "network {net_addr:?}, encrypted {doh_addr:?}");
            assert_eq!((net_hits.load(Ordering::SeqCst), doh_hits.load(Ordering::SeqCst)), (1, doh_asked), "{want}");
        }
    }

    /// A network's answer for one of its own names stays on that network: after a move to a
    /// network without that search domain, the name is asked of the encrypted resolver again
    /// instead of being served the old network's public answer from the cache.
    #[tokio::test]
    async fn a_network_name_answer_does_not_follow_the_phone_to_another_network() {
        let a = |s: &str| vec![s.parse::<IpAddr>().unwrap()];
        let (net1, _) = fake_resolver_with(0, [6, 6, 6, 6]).await;
        let (silent, _) = crate::upstream::testing::doh_answering(None).await;
        let shared = Shared::new(Config { resolve_uids: false, ..Config::default() });
        shared.upstream.store(Arc::new(silent));
        shared.set_network_info("Wi-Fi", vec!["bank.example".into()]);
        shared.set_network(vec![net1], true, false, 1);
        assert_eq!(crate::resolve_with(&shared, "www.bank.example", false).await.unwrap().addrs, a("6.6.6.6"));
        let (net2, _) = fake_resolver_with(0, [5, 5, 5, 5]).await;
        let (doh, doh_hits) = crate::upstream::testing::doh_answering(Some([1, 2, 3, 4])).await;
        shared.upstream.store(Arc::new(doh));
        shared.set_network_info("Mobile data", vec![]);
        shared.set_network(vec![net2], true, false, 2);
        assert_eq!(crate::resolve_with(&shared, "www.bank.example", false).await.unwrap().addrs, a("1.2.3.4"));
        assert_eq!(doh_hits.load(Ordering::SeqCst), 1);
    }

    /// The same for an answer still on its way when the phone moves: it reaches the app that
    /// asked, but is not kept for the next network.
    #[tokio::test]
    async fn a_network_name_answer_in_flight_during_a_move_is_not_kept() {
        let a = |s: &str| vec![s.parse::<IpAddr>().unwrap()];
        let (net1, _) = fake_resolver_with(0, [6, 6, 6, 6]).await;
        let doh = crate::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network_info("Wi-Fi", vec!["bank.example".into()]);
        shared.set_network(vec![net1], true, false, 1);
        let s = shared.clone();
        let first = tokio::spawn(async move { crate::resolve_with(&s, "www.bank.example", false).await });
        tokio::time::sleep(Duration::from_millis(150)).await;
        let (net2, _) = fake_resolver_with(0, [5, 5, 5, 5]).await;
        let (live, _) = crate::upstream::testing::doh_answering(Some([1, 2, 3, 4])).await;
        shared.upstream.store(Arc::new(live));
        shared.set_network_info("Mobile data", vec![]);
        shared.set_network(vec![net2], true, false, 2);
        assert_eq!(first.await.unwrap().unwrap().addrs, a("6.6.6.6"), "the app that asked gets its answer");
        assert_eq!(crate::resolve_with(&shared, "www.bank.example", false).await.unwrap().addrs, a("1.2.3.4"));
    }

    /// The check with the encrypted resolver waits little: on a network that blocks it, a
    /// network name with a public address still gets the network's answer within about a second
    /// (not the encrypted resolver's connect timeout).
    #[tokio::test]
    async fn an_unreachable_encrypted_resolver_delays_network_names_little() {
        let (net, _) = fake_resolver_with(0, [6, 6, 6, 6]).await;
        let doh = crate::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network_info("Wi-Fi", vec!["example.test".into()]);
        shared.set_network(vec![net], true, false, 1);
        let t0 = Instant::now();
        let r = crate::resolve_with(&shared, "www.example.test", false).await.unwrap();
        assert_eq!(r.addrs, vec!["6.6.6.6".parse::<IpAddr>().unwrap()]);
        assert!(t0.elapsed() < Duration::from_millis(1800), "{:?}", t0.elapsed());
    }

    /// The encrypted check runs to its end when nobody waits for it any more: its failed dial is
    /// recorded, so the next lookups fail at once instead of dialling again.
    #[tokio::test]
    async fn an_abandoned_encrypted_check_still_records_its_failed_dial() {
        let (net, _) = fake_resolver_with(0, [6, 6, 6, 6]).await;
        let doh = crate::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network_info("Wi-Fi", vec!["example.test".into()]);
        shared.set_network(vec![net], true, false, 1);
        crate::resolve_with(&shared, "www.example.test", false).await.unwrap();
        let t0 = Instant::now();
        while shared.upstream.load().dial_failed_at() == 0 && t0.elapsed() < Duration::from_secs(12) {
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        assert!(shared.upstream.load().dial_failed_at() > 0, "the dial was cancelled, not recorded");
    }

    /// A resolver that answers every query with SERVFAIL after `delay_ms`.
    async fn failing_resolver(delay_ms: u64) -> SocketAddr {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                let r = dns::error_response(&buf[..n], &q, dns::RCODE_SERVFAIL);
                let s = server.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    s.send_to(&r, from).await.unwrap();
                });
            }
        });
        addr
    }

    /// A cached public A answer `9.9.9.9` for `name` with `ttl`.
    fn cache_answer(shared: &Shared, name: &str, ttl: u32) {
        let raw = dns::build_query(1, name, dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut r = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, ttl);
        let l = r.len();
        r[l - 15..l - 11].copy_from_slice(&[9, 9, 9, 9]);
        let info = dns::inspect(&r).unwrap();
        let key = Key { name: name.into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        assert!(shared.cache.lock().insert(key, &r, &info));
    }

    /// A client that asked without EDNS gets no OPT record back (RFC 6891), also when the
    /// answer comes from the cache, where an EDNS client's answer with one was stored.
    #[tokio::test]
    async fn a_client_without_edns_gets_no_opt_record() {
        let (up, _) = fake_resolver(0).await;
        let shared = shared_with(up);
        cache_answer(&shared, "plain.test", 300);
        let mut q = dns::build_query(9, "plain.test", dns::TYPE_A);
        assert!(dns::parse_query(&q).unwrap().edns);
        q.truncate(q.len() - 11);
        q[10..12].copy_from_slice(&[0, 0]);
        assert!(!dns::parse_query(&q).unwrap().edns);
        let mut pkt = Vec::new();
        packet::build_udp(CLIENT.parse().unwrap(), RESOLVER.parse().unwrap(), &q, &mut pkt);
        let got = run_loop(shared.clone(), vec![pkt], 1).await;
        let a = &got[0];
        assert_eq!(dns::inspect(a).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()], "from the cache");
        assert_eq!(u16::from_be_bytes([a[10], a[11]]), 0, "an additional record (OPT) in the answer");
    }

    /// After a move to another network, an app's first lookup of a name cached on the old one is
    /// asked on the new network (the old network's addresses may be CDN nodes that serve only
    /// its customers); when the new network's resolver fails, the old answer still covers it.
    #[tokio::test]
    async fn after_a_move_the_new_network_answers_first() {
        let (old, _) = fake_resolver(0).await;
        let shared = shared_with(old);
        cache_answer(&shared, "img.test", 300);
        cache_answer(&shared, "other.test", 300);
        let (new, hits) = fake_resolver_with(0, [5, 6, 7, 8]).await;
        shared.set_network(vec![new], true, false, 2);
        let got = run_loop(shared.clone(), vec![query_packet(1, "img.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["5.6.7.8".parse::<IpAddr>().unwrap()], "the new network's address");
        assert_eq!(hits.load(Ordering::SeqCst), 1);
        let r = crate::resolve_with(&shared, "other.test", false).await.unwrap();
        assert_eq!((r.addrs, r.cached), (vec!["5.6.7.8".parse::<IpAddr>().unwrap()], false), "the proxy's lookups too");
        // Fetched on this network: answered from the cache again.
        run_loop(shared.clone(), vec![query_packet(2, "img.test", 53)], 1).await;
        assert_eq!(hits.load(Ordering::SeqCst), 2);
        // A network whose resolver fails: the answer from before covers it.
        cache_answer(&shared, "kept.test", 300);
        shared.set_network(vec![failing_resolver(0).await], true, false, 3);
        let got = run_loop(shared.clone(), vec![query_packet(3, "kept.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()]);
    }

    /// An expired answer served because the resolver failed is checked for CNAME cloaking like
    /// every other cached answer: a name that went through a listed tracker stays blocked.
    #[tokio::test]
    async fn a_failure_answer_is_checked_for_cloaking() {
        let shared = shared_with(failing_resolver(0).await);
        let mut cfg = (**shared.config.load()).clone();
        cfg.optimistic_cache = false;
        shared.set_config(cfg);
        let raw = dns::build_query(1, "shop.test", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut r = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 1);
        let l = r.len();
        r[l - 15..l - 11].copy_from_slice(&[9, 9, 9, 9]);
        let mut info = dns::inspect(&r).unwrap();
        info.cnames = vec!["x.ads.test".into()];
        let key = Key { name: "shop.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        assert!(shared.cache.lock().insert(key, &r, &info));
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let got = run_loop(shared.clone(), vec![query_packet(1, "shop.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["0.0.0.0".parse::<IpAddr>().unwrap()], "the cloaked tracker's address was served");
    }

    /// The proxy's lookup joins an app's query in flight that gets SERVFAIL: it is
    /// answered with the expired address, as the app is (it got "no address" at once).
    #[tokio::test]
    async fn joined_lookup_gets_the_stale_answer_on_servfail() {
        let up = failing_resolver(200).await;
        let shared = Shared::new(Config { resolve_uids: false, optimistic_cache: false, ..Config::default() });
        shared.set_network(vec![up], true, false, 1);
        cache_answer(&shared, "old.test", 1);
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), Arc::new(Notify::new())));
        local
            .run_until(async {
                tx.send(query_packet(1, "old.test", 53)).unwrap();
                tokio::time::sleep(Duration::from_millis(20)).await;
                let r = crate::resolve_with(&shared, "old.test", false).await.expect("the stale answer");
                assert_eq!(r.addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()]);
                wait_for(&out, 1).await;
                let app = answer(&out.0.borrow()[0]).unwrap();
                assert_eq!(dns::inspect(&app).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()], "the app's too");
            })
            .await;
    }

    /// An app's query answered from an expired entry after its resolver failed (300 ms)
    /// counts as the resolver's latency, not as a slow cache answer.
    #[tokio::test]
    async fn a_failed_upstream_wait_counts_as_upstream_latency() {
        let up = failing_resolver(300).await;
        let shared = Shared::new(Config { resolve_uids: false, optimistic_cache: false, ..Config::default() });
        shared.set_network(vec![up], true, false, 1);
        cache_answer(&shared, "stall.test", 1);
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let got = run_loop(shared.clone(), vec![query_packet(1, "stall.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()]);
        tokio::time::sleep(Duration::from_millis(50)).await;
        {
            let s = shared.stats.lock();
            assert!(s.local_latency.percentile(0.99) < 300_000, "{}", s.local_latency.percentile(0.99));
            assert!(s.upstream_latency.percentile(0.99) >= 250_000, "{}", s.upstream_latency.percentile(0.99));
        }
        // Without a network the lookup fails at once: that says nothing about the resolver, and
        // stays out of its histogram (one such sample would pull its median down to ~1 ms).
        shared.set_network(vec![], true, false, 0);
        let got = run_loop(shared.clone(), vec![query_packet(2, "stall.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["9.9.9.9".parse::<IpAddr>().unwrap()]);
        tokio::time::sleep(Duration::from_millis(50)).await;
        let s = shared.stats.lock();
        assert!(s.upstream_latency.percentile(0.5) >= 250_000, "{}", s.upstream_latency.percentile(0.5));
    }

    /// After a failed dial of the encrypted resolver, queries fail at once for 3 s ("unreachable
    /// a moment ago"); those instant refusals of our own say nothing about the resolver and stay
    /// out of its latency (counted, they pull its p50 down to ~16 µs while DNS fails).
    #[tokio::test]
    async fn instant_refusals_are_not_resolver_latency() {
        let closed = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let doh = crate::UpstreamConfig::Doh { url: format!("https://dns.test:{closed}/dns-query"), bootstrap: vec!["127.0.0.1".parse().unwrap()] };
        let shared = Shared::new(Config { resolve_uids: false, upstream: doh, ..Config::default() });
        shared.set_network(vec!["127.0.0.1:9".parse().unwrap()], true, false, 1);
        run_loop(shared.clone(), vec![query_packet(1, "a.test", 53)], 1).await;
        let dial = shared.stats.lock().upstream_latency.count();
        run_loop(shared.clone(), (2..6).map(|i| query_packet(i, &format!("n{i}.test"), 53)).collect(), 4).await;
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(shared.stats.lock().upstream_latency.count(), dial, "the refused queries were counted");
    }

    /// IPv4-only answers: an allowed name's AAAA lookup is answered at
    /// once with no address and never asked upstream, its A lookup as usual, a blocked name keeps
    /// its block answer, and the proxy's own lookups ask for IPv4 only. Off, or on a network that
    /// cannot reach IPv4, AAAA lookups go upstream as before.
    #[tokio::test]
    async fn ipv4_only_answers_aaaa_with_no_address() {
        fn typed(id: u16, name: &str, qtype: u16) -> Vec<u8> {
            let mut out = Vec::new();
            packet::build_udp(CLIENT.parse().unwrap(), RESOLVER.parse().unwrap(), &dns::build_query(id, name, qtype), &mut out);
            out
        }
        let (up, hits) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: false, ipv4_only: true, ..Config::default() });
        let (lists, _) = matcher::compile(&[Source { name: "l", text: "||ads.test^\n", user: false, allow: false }]);
        let (user, _) = matcher::compile(&[Source { name: "u", text: "", user: true, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(lists).unwrap(), user: Table::from_bytes(user).unwrap() });
        shared.set_network(vec![up], true, true, 1);
        let got =
            run_loop(shared.clone(), vec![typed(1, "a.test", dns::TYPE_AAAA), typed(2, "a.test", dns::TYPE_A), typed(3, "ads.test", dns::TYPE_AAAA)], 3).await;
        let by_id = |id: u16| got.iter().find(|r| dns::id_of(r) == id).unwrap();
        assert_eq!(dns::rcode_of(by_id(1)), dns::RCODE_NOERROR);
        assert!(dns::inspect(by_id(1)).unwrap().addrs.is_empty(), "no IPv6 address");
        assert_eq!(dns::inspect(by_id(2)).unwrap().addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        assert_eq!(dns::inspect(by_id(3)).unwrap().addrs, vec!["::".parse::<IpAddr>().unwrap()], "the block answer");
        assert_eq!(hits.load(Ordering::SeqCst), 1, "only the A lookup went upstream");
        let r = crate::resolve_with(&shared, "b.test", false).await.unwrap();
        assert!(r.addrs.iter().all(|ip| ip.is_ipv4()), "{:?}", r.addrs);
        assert_eq!(hits.load(Ordering::SeqCst), 2, "the proxy asked for A only");
        assert!(crate::resolve_family(&shared, "b.test", true).await.unwrap().0.is_empty());
        // A network without IPv4 (no NAT64 either) keeps its IPv6 answers.
        shared.set_network(vec![up], false, true, 2);
        run_loop(shared.clone(), vec![typed(4, "c.test", dns::TYPE_AAAA)], 1).await;
        assert_eq!(hits.load(Ordering::SeqCst), 3);
        // Off: as before.
        shared.set_network(vec![up], true, true, 3);
        shared.set_config(Config { resolve_uids: false, ..Config::default() });
        run_loop(shared.clone(), vec![typed(5, "d.test", dns::TYPE_AAAA)], 1).await;
        assert_eq!(hits.load(Ordering::SeqCst), 4);
    }

    /// The switch is a workaround for the network, not a filter: a paused protection keeps
    /// answering AAAA lookups with no address (blocking is what a pause turns off), for the
    /// tunnel's lookups and the proxy's.
    #[tokio::test]
    async fn ipv4_only_answers_stay_on_while_paused() {
        let (up, hits) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: false, ipv4_only: true, pause_left_ms: Some(i64::MAX as u64), ..Config::default() });
        let (lists, _) = matcher::compile(&[Source { name: "l", text: "||ads.test^\n", user: false, allow: false }]);
        let (user, _) = matcher::compile(&[Source { name: "u", text: "", user: true, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(lists).unwrap(), user: Table::from_bytes(user).unwrap() });
        shared.set_network(vec![up], true, true, 1);
        assert!(!shared.filtering_active(&shared.config.load()), "the pause is not on");
        let mut aaaa = Vec::new();
        packet::build_udp(CLIENT.parse().unwrap(), RESOLVER.parse().unwrap(), &dns::build_query(1, "a.test", dns::TYPE_AAAA), &mut aaaa);
        let got = run_loop(shared.clone(), vec![aaaa], 1).await;
        assert_eq!(dns::rcode_of(&got[0]), dns::RCODE_NOERROR);
        assert!(dns::inspect(&got[0]).unwrap().addrs.is_empty(), "an IPv6 address while paused: {:?}", dns::inspect(&got[0]).unwrap().addrs);
        assert_eq!(hits.load(Ordering::SeqCst), 0, "the AAAA lookup went upstream");
        // Blocking is off while paused: a listed name is asked as any other.
        let got = run_loop(shared.clone(), vec![query_packet(2, "ads.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        let r = crate::resolve_with(&shared, "b.test", false).await.unwrap();
        assert!(r.addrs.iter().all(|ip| ip.is_ipv4()), "{:?}", r.addrs);
    }

    /// A name an allow rule matches is not blocked for its CNAME chain (user allow and the
    /// lists' important allows); without the allow it is.
    #[tokio::test]
    async fn allowed_names_skip_the_cname_check() {
        let (up, _) = fake_resolver(0).await;
        let shared = Shared::new(Config { resolve_uids: false, ..Config::default() });
        let (lists, _) = matcher::compile(&[Source {
            name: "l",
            text: concat!(
                "||tracker.test^\n",
                "||imp-tracker.test^$important\n",
                "@@||vip.test^$important\n",
                "@@||allow-plain.test^\n",
                "@@||allow-vs-imp.test^\n",
                "@@||vip-vs-user.test^$important\n",
            ),
            user: false,
            allow: false,
        }]);
        let (user, _) = matcher::compile(&[Source { name: "u", text: "@@||shop.test^\n||user-tracker.test^\n", user: true, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(lists).unwrap(), user: Table::from_bytes(user).unwrap() });
        shared.set_network(vec![up], true, false, 1);
        let cases = [
            ("shop.test", "x.tracker.test"),
            ("vip.test", "x.tracker.test"),
            ("plain.test", "x.tracker.test"),
            ("allow-plain.test", "x.tracker.test"),
            ("allow-vs-imp.test", "x.imp-tracker.test"),
            ("vip-vs-user.test", "x.user-tracker.test"),
            ("allow-vs-user.test", "x.user-tracker.test"),
        ];
        for (name, target) in cases {
            let raw = dns::build_query(1, name, dns::TYPE_A);
            let q = dns::parse_query(&raw).unwrap();
            let mut r = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
            let l = r.len();
            r[l - 15..l - 11].copy_from_slice(&[1, 2, 3, 4]);
            let mut info = dns::inspect(&r).unwrap();
            info.cnames = vec![target.into()];
            let key = Key { name: name.into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
            assert!(shared.cache.lock().insert(key, &r, &info));
        }
        let queries: Vec<_> = cases.iter().enumerate().map(|(i, (name, _))| query_packet(i as u16 + 1, name, 53)).collect();
        let got = run_loop(shared, queries, cases.len()).await;
        let addr = |r: &Vec<u8>| dns::inspect(r).unwrap().addrs[0].to_string();
        assert_eq!(addr(&got[0]), "1.2.3.4", "user allow beats list block");
        assert_eq!(addr(&got[1]), "1.2.3.4", "important allow beats list block");
        assert_eq!(addr(&got[2]), "0.0.0.0", "no allow: CNAME cloaking blocked");
        assert_eq!(addr(&got[3]), "1.2.3.4", "plain allow beats plain block");
        assert_eq!(addr(&got[4]), "0.0.0.0", "important block beats plain allow");
        assert_eq!(addr(&got[5]), "0.0.0.0", "user block beats important allow");
        assert_eq!(addr(&got[6]), "0.0.0.0", "user block beats missing allow");
    }

    /// An upstream SERVFAIL is covered by an expired answer when there is one.
    #[tokio::test]
    async fn servfail_is_covered_by_a_stale_answer() {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let mut n_q = 0;
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                n_q += 1;
                let q = dns::parse_query(&buf[..n]).unwrap();
                let r = if n_q == 1 {
                    let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 1);
                    let l = r.len();
                    r[l - 15..l - 11].copy_from_slice(&[5, 6, 7, 8]);
                    r
                } else {
                    dns::error_response(&buf[..n], &q, dns::RCODE_SERVFAIL)
                };
                server.send_to(&r, from).await.unwrap();
            }
        });
        let shared = shared_with(addr);
        let mut cfg = (**shared.config.load()).clone();
        cfg.optimistic_cache = false;
        shared.set_config(cfg);
        let got = run_loop(shared.clone(), vec![query_packet(1, "flaky.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs[0].to_string(), "5.6.7.8");
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let got = run_loop(shared.clone(), vec![query_packet(2, "flaky.test", 53)], 1).await;
        let info = dns::inspect(&got[0]).unwrap();
        assert_eq!((info.rcode, info.addrs[0].to_string()), (dns::RCODE_NOERROR, "5.6.7.8".to_string()), "the old answer, not SERVFAIL");
        assert_eq!(shared.health_json(10)["counts"]["dns_stale_served"], 1);
    }

    /// An answer too big for a client without EDNS goes as "truncated" at once.
    #[tokio::test]
    async fn too_big_answers_are_truncated() {
        let (up, _) = fake_resolver(0).await;
        let shared = shared_with(up);
        let raw = dns::build_query(9, "big.test", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut r = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = r.len();
        r[l - 15..l - 11].copy_from_slice(&[9, 9, 9, 9]);
        let info = dns::inspect(&r).unwrap();
        r.resize(1500, 0);
        shared.cache.lock().insert(Key { name: "big.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false }, &r, &info);
        // The same question without its OPT record (no EDNS: 512 bytes at most).
        let mut plain = raw.clone();
        plain.truncate(plain.len() - 11);
        plain[11] = 0;
        let mut pkt = Vec::new();
        packet::build_udp(CLIENT.parse().unwrap(), RESOLVER.parse().unwrap(), &plain, &mut pkt);
        let got = run_loop(shared.clone(), vec![pkt, query_packet(10, "big.test", 53)], 2).await;
        assert!(got[0][2] & 0x02 != 0 && got[0].len() < 512, "TC for the 512-byte client");
        assert_eq!(got[1].len(), 1500, "an EDNS client takes it");
        assert_eq!(shared.counters.truncated.load(Ordering::Relaxed), 1);
    }

    /// `name` encoded as DNS labels.
    fn labels(name: &str) -> Vec<u8> {
        let mut out = Vec::new();
        for l in name.split('.') {
            out.push(l.len() as u8);
            out.extend_from_slice(l.as_bytes());
        }
        out.push(0);
        out
    }

    /// A resolver on an IPv6-only network with DNS64: `dns64.test` is a CNAME to a blocked
    /// tracker with a synthesized AAAA (64:ff9b::/96), `big6.test` has 50 AAAA records (about
    /// 1,450 bytes, more than IPv6's 1,280-byte minimum MTU).
    async fn dns64_resolver() -> SocketAddr {
        let server = UdpSocket::bind("[::1]:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                // The question without its OPT record, then the answers.
                let mut r = buf[..n - if q.edns { 11 } else { 0 }].to_vec();
                r[2] = 0x81;
                r[3] = 0x80;
                r[10..12].copy_from_slice(&[0, 0]);
                let synth = |v4: [u8; 4]| -> [u8; 16] {
                    let mut a = [0u8; 16];
                    a[..4].copy_from_slice(&[0, 0x64, 0xff, 0x9b]);
                    a[12..].copy_from_slice(&v4);
                    a
                };
                let rr = |r: &mut Vec<u8>, name: &[u8], rtype: u16, data: &[u8]| {
                    r.extend_from_slice(name);
                    r.extend_from_slice(&rtype.to_be_bytes());
                    r.extend_from_slice(&[0, 1, 0, 0, 1, 44]);
                    r.extend_from_slice(&(data.len() as u16).to_be_bytes());
                    r.extend_from_slice(data);
                };
                let count = match q.name.as_str() {
                    "dns64.test" => {
                        let target = labels("pixel.ads.test");
                        rr(&mut r, &[0xC0, 12], 5, &target);
                        rr(&mut r, &target, dns::TYPE_AAAA, &synth([1, 2, 3, 4]));
                        2u16
                    }
                    _ => {
                        for i in 0..50u8 {
                            rr(&mut r, &[0xC0, 12], dns::TYPE_AAAA, &synth([203, 0, 113, i]));
                        }
                        50
                    }
                };
                r[6..8].copy_from_slice(&count.to_be_bytes());
                server.send_to(&r, from).await.unwrap();
            }
        });
        addr
    }

    /// Apps on IPv6 ask the tunnel's IPv6 resolver address: a blocked AAAA is answered `::`,
    /// a DNS64-synthesized AAAA whose CNAME chain holds a blocked name stays blocked, an answer
    /// over 1,280 bytes reaches an EDNS client whole, and a query to a routed public resolver's
    /// IPv6 address ("Block DNS bypass") is answered from that address.
    #[tokio::test]
    async fn ipv6_clients_and_dns64_answers() {
        let resolver = dns64_resolver().await;
        let shared = shared_with(resolver);
        shared.set_network(vec![resolver], false, true, 1);
        let client: SocketAddr = "[fd00:ad::2]:40000".parse().unwrap();
        let tun: SocketAddr = "[fd00:ad::53]:53".parse().unwrap();
        let hijacked: SocketAddr = "[2001:4860:4860::8888]:53".parse().unwrap();
        let q6 = |id: u16, name: &str, to: SocketAddr| {
            let mut out = Vec::new();
            packet::build_udp(client, to, &dns::build_query(id, name, dns::TYPE_AAAA), &mut out);
            out
        };
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), stop.clone()));
        local
            .run_until(async {
                for (i, p) in [q6(1, "ads.test", tun), q6(2, "dns64.test", tun), q6(3, "big6.test", tun), q6(4, "big6.test", hijacked)].into_iter().enumerate()
                {
                    tx.send(p).unwrap();
                    wait_for(&out, i + 1).await;
                }
            })
            .await;
        stop.notify_one();
        let got: Vec<(SocketAddr, SocketAddr, usize, Vec<u8>)> = out
            .0
            .borrow()
            .iter()
            .map(|p| match packet::parse(p) {
                packet::Packet::Udp(u) => (u.src, u.dst, p.len(), u.payload.to_vec()),
                other => panic!("{other:?}"),
            })
            .collect();
        let unspecified: std::net::IpAddr = "::".parse().unwrap();
        for (i, (from, to, _, r)) in got.iter().enumerate() {
            assert_eq!((dns::id_of(r), *to), (i as u16 + 1, client));
            assert_eq!(*from, if i == 3 { hijacked } else { tun }, "answer {} comes from the address asked", i + 1);
        }
        assert_eq!(dns::inspect(&got[0].3).unwrap().addrs, vec![unspecified], "blocked AAAA");
        assert_eq!(dns::inspect(&got[1].3).unwrap().addrs, vec![unspecified], "DNS64 answer aliasing a blocked tracker");
        for (_, _, len, r) in &got[2..] {
            let info = dns::inspect(r).unwrap();
            assert!(!info.truncated && info.addrs.len() == 50 && *len > 1280, "{len} bytes, {} addresses", info.addrs.len());
        }
    }

    /// A query from an app and the HTTPS filter's lookup of the same name at the same
    /// moment make one upstream query.
    #[tokio::test]
    async fn tunnel_and_proxy_share_one_query() {
        let (up, hits) = fake_resolver(200).await;
        let shared = shared_with(up);
        let s2 = shared.clone();
        let proxy = tokio::spawn(async move { crate::resolve_with(&s2, "both.test", false).await.map(|r| r.addrs) });
        tokio::time::sleep(Duration::from_millis(20)).await;
        let got = run_loop(shared.clone(), vec![query_packet(1, "both.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().addrs[0].to_string(), "1.2.3.4");
        assert_eq!(proxy.await.unwrap().unwrap()[0].to_string(), "1.2.3.4");
        assert_eq!(hits.load(Ordering::SeqCst), 1, "one upstream query for both paths");
    }

    /// A post-change app query does not join a pre-change proxy lookup across an answer-generation
    /// bump, and the old lookup finishing with a public IP neither overwrites the new network's
    /// cache nor marks the name as publicly seen on the new network.
    #[tokio::test]
    async fn post_change_app_query_does_not_join_or_cache_pre_change_lookup() {
        let old_srv = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let old_addr = old_srv.local_addr().unwrap();
        let old_asked = Arc::new(Notify::new());
        let old_go = Arc::new(Notify::new());
        {
            let (srv, asked, go) = (old_srv.clone(), old_asked.clone(), old_go.clone());
            tokio::spawn(async move {
                let mut buf = [0u8; 512];
                let (n, from) = srv.recv_from(&mut buf).await.unwrap();
                asked.notify_one();
                go.notified().await;
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[203, 0, 113, 5]);
                let _ = srv.send_to(&r, from).await;
            });
        }
        let new_srv = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let new_addr = new_srv.local_addr().unwrap();
        {
            let srv = new_srv.clone();
            tokio::spawn(async move {
                let mut buf = [0u8; 512];
                loop {
                    let Ok((n, from)) = srv.recv_from(&mut buf).await else { break };
                    let q = dns::parse_query(&buf[..n]).unwrap();
                    let r = dns::error_response(&buf[..n], &q, dns::RCODE_SERVFAIL);
                    let _ = srv.send_to(&r, from).await;
                }
            });
        }

        let shared = Shared::new(Config::default());
        shared.set_network(vec![old_addr], true, false, 1);
        let s2 = shared.clone();
        let proxy = tokio::spawn(async move { crate::resolve_with(&s2, "rebind.test", false).await });
        old_asked.notified().await;

        // Switch resolvers on the same handle (bumps answer_generation without tearing down the
        // pre-change UDP exchange) while the proxy lookup is still waiting on the old resolver.
        shared.set_network(vec![new_addr], true, false, 1);
        let got = run_loop(shared.clone(), vec![query_packet(1, "rebind.test", 53)], 1).await;
        assert_eq!(dns::inspect(&got[0]).unwrap().rcode, dns::RCODE_SERVFAIL, "app query should ask new resolver, not wait on old lookup");

        old_go.notify_one();
        let old_res = proxy.await.unwrap().unwrap();
        assert_eq!(old_res.addrs[0].to_string(), "203.0.113.5");
        let key = Key { name: "rebind.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        assert!(
            matches!(shared.cache.lock().get(&key, 2, false, crate::clock::boot_ms()), Lookup::Miss),
            "pre-change answer must not populate new network cache"
        );
        assert!(!shared.saw_public_recently("rebind.test"), "pre-change public answer must not poison new network public_seen");
    }

    /// A second tunnel query arriving after a resolver change on the same network handle must not
    /// coalesce onto a pre-change tunnel lookup still waiting on the old resolver.
    #[tokio::test]
    async fn tunnel_queries_do_not_coalesce_across_resolver_change() {
        let old_srv = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let old_addr = old_srv.local_addr().unwrap();
        let old_asked = Arc::new(Notify::new());
        let old_go = Arc::new(Notify::new());
        {
            let (srv, asked, go) = (old_srv.clone(), old_asked.clone(), old_go.clone());
            tokio::spawn(async move {
                let mut buf = [0u8; 512];
                let (n, from) = srv.recv_from(&mut buf).await.unwrap();
                asked.notify_one();
                go.notified().await;
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[203, 0, 113, 11]);
                let _ = srv.send_to(&r, from).await;
            });
        }
        let new_srv = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let new_addr = new_srv.local_addr().unwrap();
        {
            let srv = new_srv.clone();
            tokio::spawn(async move {
                let mut buf = [0u8; 512];
                while let Ok((n, from)) = srv.recv_from(&mut buf).await {
                    let q = dns::parse_query(&buf[..n]).unwrap();
                    let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                    let l = r.len();
                    let at = if q.edns { l - 11 - 4 } else { l - 4 };
                    r[at..at + 4].copy_from_slice(&[198, 51, 100, 22]);
                    let _ = srv.send_to(&r, from).await;
                }
            });
        }

        let shared = Shared::new(Config { resolve_uids: false, ..Config::default() });
        shared.set_network(vec![old_addr], true, false, 1);
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        let loop_ = local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), stop.clone()));
        local
            .run_until(async {
                tx.send(query_packet(101, "split.test", 53)).unwrap();
                old_asked.notified().await;
                // Switch resolvers on the same handle while tunnel query 101 is still in flight.
                shared.set_network(vec![new_addr], true, false, 1);
                tx.send(query_packet(102, "split.test", 53)).unwrap();
                wait_for(&out, 1).await;
                let first_reply = answer(&out.0.borrow()[0]).expect("reply for query 102");
                assert_eq!(dns::id_of(&first_reply), 102);
                assert_eq!(dns::inspect(&first_reply).unwrap().addrs[0].to_string(), "198.51.100.22");
                // Releasing the old resolver answers query 101 without overwriting cache.
                old_go.notify_one();
                wait_for(&out, 2).await;
                let second_reply = answer(&out.0.borrow()[1]).expect("reply for query 101");
                assert_eq!(dns::id_of(&second_reply), 101);
                assert_eq!(dns::inspect(&second_reply).unwrap().addrs[0].to_string(), "203.0.113.11");
            })
            .await;
        stop.notify_one();
        let _ = local.run_until(loop_).await;
        let key = Key { name: "split.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        let Lookup::Fresh(cached, _) = shared.cache.lock().get(&key, 3, false, crate::clock::boot_ms()) else {
            panic!("expected new resolver answer cached");
        };
        assert_eq!(dns::inspect(&cached).unwrap().addrs[0].to_string(), "198.51.100.22");
    }

    /// A stale cached entry whose CNAME alias is blocked still schedules a bounded background
    /// refresh so a clean upstream change takes effect on the next lookup instead of staying
    /// blocked for the entire optimistic stale window.
    #[tokio::test]
    async fn stale_blocked_cname_schedules_background_refresh() {
        let (up, hits) = fake_resolver(0).await;
        let shared = shared_with(up);
        let (lists, _) = matcher::compile(&[Source { name: "l", text: "||tracker.test^\n", user: false, allow: false }]);
        let (user, _) = matcher::compile(&[Source { name: "u", text: "", user: true, allow: false }]);
        shared.set_filters(Filters { lists: Table::from_bytes(lists).unwrap(), user: Table::from_bytes(user).unwrap() });

        // Seed cache with a 1-second entry aliased to blocked tracker.test.
        let key = Key { name: "shop.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        let raw = dns::build_query(1, "shop.test", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 1);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 33]);
        let mut info = dns::inspect(&resp).unwrap();
        info.cnames = vec!["tracker.test".into()];
        assert!(shared.cache.lock().insert(key.clone(), &resp, &info));

        // Let the entry cross TTL into the optimistic stale window.
        tokio::time::sleep(Duration::from_millis(1100)).await;
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        let loop_ = local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), stop.clone()));
        local
            .run_until(async {
                tx.send(query_packet(201, "shop.test", 53)).unwrap();
                wait_for(&out, 1).await;
                let first = answer(&out.0.borrow()[0]).expect("first reply");
                assert_eq!(dns::inspect(&first).unwrap().addrs[0].to_string(), "0.0.0.0", "stale CNAME stays blocked immediately");
                // Wait for the background refresh to reach upstream and populate the clean reply.
                for _ in 0..40 {
                    if hits.load(Ordering::SeqCst) >= 1 && matches!(shared.cache.lock().get(&key, 2, false, crate::clock::boot_ms()), Lookup::Fresh(_, None)) {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(25)).await;
                }
                assert!(hits.load(Ordering::SeqCst) >= 1, "stale blocked CNAME must trigger background refresh");
                tx.send(query_packet(202, "shop.test", 53)).unwrap();
                wait_for(&out, 2).await;
                let second = answer(&out.0.borrow()[1]).expect("second reply");
                assert_eq!(dns::inspect(&second).unwrap().addrs[0].to_string(), "1.2.3.4", "clean refreshed answer should now be served");
            })
            .await;
        stop.notify_one();
        let _ = local.run_until(loop_).await;
    }

    /// An unreachable upstream with nothing cached: SERVFAIL, recorded once. The loop stops on
    /// its own signal while idle.
    #[tokio::test]
    async fn tun_loop_failure_and_stop() {
        let dead = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let addr = dead.local_addr().unwrap();
        drop(dead);
        let shared = shared_with(addr);
        let (tx, rx) = mpsc::unbounded_channel();
        let out = VecWriter::default();
        let local = tokio::task::LocalSet::new();
        let stop = Arc::new(Notify::new());
        let loop_ = local.spawn_local(serve(shared.clone(), ChanReader(rx), out.clone(), stop.clone()));
        local
            .run_until(async {
                tx.send(query_packet(9, "gone.test", 53)).unwrap();
                for _ in 0..500 {
                    if !out.0.borrow().is_empty() {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(20)).await;
                }
                let r = answer(&out.0.borrow()[0]).expect("an answer");
                assert_eq!(dns::inspect(&r).unwrap().rcode, dns::RCODE_SERVFAIL);
                assert_eq!(shared.counters.upstream_errors.load(Ordering::Relaxed), 1);
            })
            .await;
        stop.notify_one();
        tokio::time::timeout(Duration::from_secs(2), local.run_until(loop_)).await.expect("stops on its signal").unwrap().unwrap();
        drop(tx);
    }
}
