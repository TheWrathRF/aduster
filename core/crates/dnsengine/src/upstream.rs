//! Upstream resolvers: the network's own DNS over UDP (default), DNS-over-HTTPS (h2) and
//! DNS-over-TLS (pipelined). Encrypted connections are reused while queries flow and closed
//! after a short idle period so they never keep the radio awake with keepalives.

use crate::dns;
use crate::tls;
use bytes::Bytes;
use http_body_util::{BodyExt, Full};
use hyper::client::conn::http2::SendRequest;
use hyper_util::rt::{TokioExecutor, TokioIo};
use parking_lot::Mutex;
use rustls_pki_types::ServerName;
use std::collections::HashMap;
use std::io::{self, ErrorKind};
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt, WriteHalf};
use tokio::net::{TcpStream, UdpSocket};
use tokio::sync::oneshot;
use tokio_rustls::TlsConnector;
use tokio_rustls::client::TlsStream;

/// A query exchange with one server, boxed so the second server of a race can start later.
type Exchange<'a> = std::pin::Pin<Box<dyn std::future::Future<Output = io::Result<Vec<u8>>> + Send + 'a>>;

/// One server gets this long in total; the query is resent (same ID, same socket, so a late
/// answer to an earlier copy still counts) at the offsets below. A single lost datagram on
/// Wi-Fi then costs 0.7 s instead of a failed lookup.
const UDP_BUDGET: Duration = Duration::from_millis(3500);
const UDP_RESEND_MS: [u64; 2] = [700, 1500];
const TCP_TIMEOUT: Duration = Duration::from_millis(4000);
const TLS_TIMEOUT: Duration = Duration::from_millis(5000);
const IDLE_CLOSE: Duration = Duration::from_secs(30);

#[derive(Debug, Clone, PartialEq, Eq, serde::Deserialize, serde::Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
#[derive(Default)]
pub enum UpstreamConfig {
    /// The underlying network's resolvers (pushed separately on every network change).
    #[default]
    System,
    Doh {
        url: String,
        #[serde(default)]
        bootstrap: Vec<IpAddr>,
    },
    Dot {
        host: String,
        #[serde(default = "dot_port")]
        port: u16,
        #[serde(default)]
        bootstrap: Vec<IpAddr>,
    },
}

fn dot_port() -> u16 {
    853
}

pub enum Upstream {
    System,
    Doh(Arc<Doh>),
    Dot(Arc<Dot>),
}

impl Upstream {
    pub fn from_config(c: &UpstreamConfig) -> io::Result<Upstream> {
        Ok(match c {
            UpstreamConfig::System => Upstream::System,
            UpstreamConfig::Doh { url, bootstrap } => Upstream::Doh(Arc::new(Doh::new(url, bootstrap)?)),
            UpstreamConfig::Dot { host, port, bootstrap } => Upstream::Dot(Arc::new(Dot::new(host, *port, bootstrap))),
        })
    }

    /// Sends `q` (as received from the client) and returns the response with the client's ID.
    /// The network changed (`online`: there is one now). What belongs to the old one goes:
    /// an open connection is closed at once (a query waiting on it is asked again on the new
    /// network, not after its whole timeout), a dial running there is given up (see
    /// [`dial_on_this_network`]), and a failed dial there no longer refuses lookups. Connections
    /// and failed dials carry the network they belong to, so a result that lands after the
    /// change is never taken for the new network's.
    pub fn reset_connections(&self, online: bool) {
        let next = |n: &mut Net| {
            n.n += 1;
            n.online = online;
        };
        match self {
            Upstream::System => {}
            // Also while a query dials: the connection is reachable then too.
            Upstream::Doh(d) => {
                d.network.send_modify(next);
                d.names.clear();
                let old = d.conn.lock().take();
                drop(old);
            }
            Upstream::Dot(d) => {
                d.network.send_modify(next);
                d.names.clear();
                let old = d.conn.lock().take();
                if let Some((c, _)) = old {
                    c.close();
                }
            }
        }
    }

    /// The network's address families (both true: unknown). Not a change of network: a dial in
    /// flight goes on, and only the next one orders its addresses by them.
    pub fn set_families(&self, v4: bool, v6: bool) {
        let net = match self {
            Upstream::System => return,
            Upstream::Doh(d) => &d.network,
            Upstream::Dot(d) => &d.network,
        };
        net.send_if_modified(|n| {
            n.v4 = v4;
            n.v6 = v6;
            false
        });
    }

    pub async fn exchange(&self, system: &[SocketAddr], q: &[u8]) -> io::Result<Vec<u8>> {
        match self {
            Upstream::System => system_exchange(system, q).await,
            Upstream::Doh(d) => d.exchange(q).await,
            Upstream::Dot(d) => d.exchange(q).await,
        }
    }

    /// Which resolver this is, for the diagnostics ("system", "doh dns.example", "dot …").
    pub fn describe(&self) -> String {
        match self {
            Upstream::System => "system".into(),
            Upstream::Doh(d) => format!("doh {}", d.host),
            Upstream::Dot(d) => format!("dot {}", d.host),
        }
    }

    /// The screen is off (or on again): while it is off, an encrypted connection is closed as soon
    /// as no query is on it, now and as the last query on it ends, however it was opened. The flag
    /// is stored before the connection is looked at, and a query leaves its in-flight count
    /// before it reads the flag (both sequentially consistent): one of the two closes it.
    pub fn set_screen_off(&self, off: bool) {
        match self {
            Upstream::System => {}
            Upstream::Doh(d) => {
                d.screen_off.store(off, Ordering::SeqCst);
                if off {
                    d.close_unused();
                }
            }
            Upstream::Dot(d) => {
                d.screen_off.store(off, Ordering::SeqCst);
                if off {
                    d.close_unused();
                }
            }
        }
    }
}

/// A connection is given up on for a server error (a status of 421 or 5xx) at most this often: a
/// server that keeps answering with errors would otherwise cost a new connection, two for a
/// lookup, each time.
const RETIRE_GAP_MS: u64 = 10_000;
/// A query that has waited this long on a connection that was already open (it may be dead
/// without the phone knowing) is asked on a new connection too; the first answer wins. The wait
/// is a timer of the query, it exists only while the query does.
const RACE_AFTER: Duration = Duration::from_millis(1000);

/// Whether a connection may be given up on now (`last`: when one last was, boot ms, 0 for never):
/// noted when it may.
fn retire_allowed(last: &AtomicU64, now: u64) -> bool {
    let at = last.load(Ordering::Relaxed);
    if at != 0 && now.saturating_sub(at) < RETIRE_GAP_MS {
        return false;
    }
    last.store(now.max(1), Ordering::Relaxed);
    true
}

/// How long the idle watcher sleeps before looking again: until the connection's idle time is up,
/// by the boot clock (a query since its last look moved that), and a whole `idle` when it is up
/// already (a query is still waiting on it). Never a busy loop.
fn idle_wait(last_used: &AtomicU64, idle: Duration) -> Duration {
    let idle_ms = idle.as_millis() as u64;
    let left = idle_ms.saturating_sub(now_ms().saturating_sub(last_used.load(Ordering::Relaxed)));
    if left == 0 { idle } else { Duration::from_millis(left.max(5)) }
}

/// `first`, and when it has not finished after [`RACE_AFTER`], `second()` too: the first success
/// wins, and an error only once both failed (the first one's). Dropping it drops both.
async fn raced<A, B>(first: A, second: impl FnOnce() -> B) -> io::Result<Vec<u8>>
where
    A: std::future::Future<Output = io::Result<Vec<u8>>>,
    B: std::future::Future<Output = io::Result<Vec<u8>>>,
{
    tokio::pin!(first);
    tokio::select! {
        r = &mut first => return r,
        _ = tokio::time::sleep(RACE_AFTER) => {}
    }
    let second = second();
    tokio::pin!(second);
    let (mut first_err, mut second_err) = (None, None);
    loop {
        tokio::select! {
            r = &mut first, if first_err.is_none() => match r {
                Ok(v) => return Ok(v),
                Err(e) => first_err = Some(e),
            },
            r = &mut second, if second_err.is_none() => match r {
                Ok(v) => return Ok(v),
                Err(e) => second_err = Some(e),
            },
        }
        if second_err.is_some()
            && let Some(e) = first_err.take()
        {
            return Err(e);
        }
    }
}
/// After a failed dial of an encrypted resolver, queries fail at once for this long (otherwise
/// they queue behind the lock and dial again one by one, minutes in all).
const DIAL_FAILED_MS: u64 = 3000;
/// Unacknowledged data older than this kills an encrypted resolver's socket.
#[cfg(any(target_os = "linux", target_os = "android"))]
const ENCRYPTED_USER_TIMEOUT_MS: libc::c_uint = 10_000;

/// The refusal while [`dial_failed_recently`]: our own, at once, not the resolver's (kept out
/// of `upstream_latency`).
pub(crate) const DIAL_FAILED_RECENTLY: &str = "encrypted resolver unreachable a moment ago";

/// The network an encrypted resolver's connections and dials belong to: a number bumped on
/// every change ([`Upstream::reset_connections`]), whether there is a network at all, and the
/// address families it has ([`Upstream::set_families`]: which bootstrap addresses are dialled
/// first).
#[derive(Clone, Copy)]
struct Net {
    n: u64,
    online: bool,
    v4: bool,
    v6: bool,
}

fn new_net() -> tokio::sync::watch::Sender<Net> {
    tokio::sync::watch::Sender::new(Net { n: 0, online: true, v4: true, v6: true })
}

/// The network's address families (v4, v6), as the dial orders its addresses by them.
fn families(network: &tokio::sync::watch::Sender<Net>) -> (bool, bool) {
    let n = *network.borrow();
    (n.v4, n.v6)
}

/// True while a dial that failed at boot ms `at` (0: none) on network `on` still counts: only
/// on that network.
fn dial_failed_recently(failed: &Mutex<(u64, u64)>, network: &tokio::sync::watch::Sender<Net>) -> bool {
    let (on, at) = *failed.lock();
    at != 0 && on == network.borrow().n && now_ms().saturating_sub(at) < DIAL_FAILED_MS
}

/// Runs `dial` on the current network: when the network changes meanwhile, the dial is given
/// up and made again on the new one, and when the network is gone, given up. A result from an
/// old network is never returned: a failure there must not refuse lookups on the new one for
/// [`DIAL_FAILED_MS`], and a connection made there is bound to it. Returns the result with the
/// network it belongs to, or None with an error when it was given up (nothing to record). A
/// network that keeps changing gets three dials.
async fn dial_on_this_network<T, F: std::future::Future<Output = io::Result<T>>>(
    network: &tokio::sync::watch::Sender<Net>,
    mut dial: impl FnMut() -> F,
) -> (Option<u64>, io::Result<T>) {
    let mut rx = network.subscribe();
    let mut last = io::Error::new(ErrorKind::NotConnected, "moved to another network while connecting");
    for _ in 0..3 {
        let net = *rx.borrow_and_update();
        if !net.online {
            return (None, Err(io::Error::new(ErrorKind::NetworkDown, "no network")));
        }
        tokio::select! {
            r = dial() => {
                if !rx.has_changed().unwrap_or(false) {
                    return (Some(net.n), r);
                }
                if let Err(e) = r {
                    last = e;
                }
            }
            Ok(()) = rx.changed() => {}
        }
    }
    (None, Err(last))
}

/// A query on an encrypted resolver while it lives: counted in flight (see `idle_for`), and as it
/// leaves (ended, or dropped by its caller) the connection is closed if the screen is off and no
/// other query is on it (nothing else would close it before the phone sleeps: the idle timer
/// stops with it).
struct Querying<'a> {
    n: &'a std::sync::atomic::AtomicUsize,
    screen_off: &'a AtomicBool,
    close: &'a (dyn Fn() + Sync),
}

impl<'a> Querying<'a> {
    fn new(n: &'a std::sync::atomic::AtomicUsize, screen_off: &'a AtomicBool, close: &'a (dyn Fn() + Sync)) -> Self {
        n.fetch_add(1, Ordering::AcqRel);
        Querying { n, screen_off, close }
    }
}

impl Drop for Querying<'_> {
    fn drop(&mut self) {
        // Left before the flag is read, both sequentially consistent (see `Upstream::set_screen_off`).
        self.n.fetch_sub(1, Ordering::SeqCst);
        if self.screen_off.load(Ordering::SeqCst) {
            (self.close)();
        }
    }
}

/// Query IDs from the system CSPRNG: together with the random source port they are what keeps
/// an off-path attacker from forging answers, so they must not be predictable.
pub fn rand_u16() -> u16 {
    use ring::rand::SecureRandom as _;
    static RNG: std::sync::OnceLock<ring::rand::SystemRandom> = std::sync::OnceLock::new();
    let mut b = [0u8; 2];
    if RNG.get_or_init(ring::rand::SystemRandom::new).fill(&mut b).is_err() {
        // Practically impossible (getrandom); fall back to the clock rather than fail a query.
        let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.subsec_nanos()).unwrap_or(0);
        return (t ^ (t >> 16)) as u16;
    }
    u16::from_ne_bytes(b)
}

/// The network's server that answered last, as (fingerprint of the server list, index): a
/// preference learned on one network never carries over to another list.
static PREFERRED: Mutex<(u64, usize)> = Mutex::new((0, 0));

/// When the servers asked so far have not answered yet, the next one is asked too (whichever
/// answers first wins): a dead server then costs a second, not its whole budget.
const SECOND_SERVER_AFTER: Duration = Duration::from_millis(1000);

fn servers_key(servers: &[SocketAddr]) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    servers.hash(&mut h);
    h.finish()
}

/// A SERVFAIL or REFUSED answer: the server could not answer now.
fn server_failed(r: &[u8]) -> bool {
    matches!(dns::rcode_of(r), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED)
}

pub(crate) async fn system_exchange(servers: &[SocketAddr], q: &[u8]) -> io::Result<Vec<u8>> {
    if servers.is_empty() {
        return Err(io::Error::new(ErrorKind::NotConnected, "no upstream DNS servers"));
    }
    let key = servers_key(servers);
    let start = {
        let p = PREFERRED.lock();
        if p.0 == key { p.1 % servers.len() } else { 0 }
    };
    if servers.len() == 1 {
        return udp_exchange(servers[0], q).await;
    }
    // Every server of the network, the one that answered last first, then in the network's
    // order; the next one is asked when those asked so far failed (at once) or have not answered
    // within SECOND_SERVER_AFTER. Two dead resolvers first (IPv6 ones on a network whose IPv6
    // does not work) then cost two seconds, not every lookup.
    let mut queue = (0..servers.len()).map(|i| (start + i) % servers.len());
    let ask = |i: usize| -> (usize, Exchange<'_>) { (i, Box::pin(udp_exchange(servers[i], q))) };
    let mut asked: Vec<(usize, Exchange<'_>)> = Vec::with_capacity(servers.len());
    asked.extend(queue.next().map(ask));
    let delay = tokio::time::sleep(SECOND_SERVER_AFTER);
    tokio::pin!(delay);
    // A server's SERVFAIL/REFUSED is kept while another one may still answer properly, so it
    // does not win the race at once; the first such answer is returned when all fail.
    let mut failed_answer: Option<Vec<u8>> = None;
    loop {
        let more = queue.len() != 0;
        tokio::select! {
            (i, r) = next_answer(&mut asked) => {
                let e = match r {
                    Ok(v) if !server_failed(&v) => {
                        *PREFERRED.lock() = (key, i);
                        return Ok(v);
                    }
                    Ok(v) => {
                        failed_answer.get_or_insert(v);
                        io::Error::other("server failure")
                    }
                    Err(e) => e,
                };
                // Failed fast (unreachable, refused, SERVFAIL): no need to wait for the delay.
                match queue.next() {
                    Some(j) => {
                        asked.push(ask(j));
                        delay.as_mut().reset(tokio::time::Instant::now() + SECOND_SERVER_AFTER);
                    }
                    None if asked.is_empty() => return failed_answer.map(Ok).unwrap_or(Err(e)),
                    None => {}
                }
            }
            _ = &mut delay, if more => {
                asked.extend(queue.next().map(ask));
                delay.as_mut().reset(tokio::time::Instant::now() + SECOND_SERVER_AFTER);
            }
        }
    }
}

/// The first of `asked` to finish, removed from it, with its server's index. Pending while
/// `asked` is empty.
async fn next_answer(asked: &mut Vec<(usize, Exchange<'_>)>) -> (usize, io::Result<Vec<u8>>) {
    std::future::poll_fn(|cx| {
        for k in 0..asked.len() {
            if let std::task::Poll::Ready(r) = asked[k].1.as_mut().poll(cx) {
                let (i, _) = asked.swap_remove(k);
                return std::task::Poll::Ready((i, r));
            }
        }
        std::task::Poll::Pending
    })
    .await
}

/// The handle of the network whose resolvers are in use (0: none known), set with them.
pub(crate) static BIND_HANDLE: AtomicU64 = AtomicU64::new(0);

/// Puts socket `fd` on the network whose resolvers are in use, so a query to that
/// network's resolver never leaves through another one during a handover. Nothing happens when
/// no network is known or binding fails (the network may just have gone): the socket follows
/// the default network then.
#[cfg(target_os = "android")]
pub fn bind_to_network(fd: std::os::fd::RawFd) {
    #[link(name = "android")]
    unsafe extern "C" {
        fn android_setsocknetwork(network: u64, fd: libc::c_int) -> libc::c_int;
    }
    let h = BIND_HANDLE.load(Ordering::Relaxed);
    if h != 0 && unsafe { android_setsocknetwork(h, fd) } != 0 {
        log::debug!("binding a socket to network {h}: {}", io::Error::last_os_error());
    }
}

#[cfg(all(unix, not(target_os = "android")))]
pub fn bind_to_network(_fd: std::os::fd::RawFd) {}

/// A connected TCP socket to `addr` on the resolvers' network.
async fn tcp_connect(addr: SocketAddr) -> io::Result<TcpStream> {
    let s = if addr.is_ipv4() { tokio::net::TcpSocket::new_v4()? } else { tokio::net::TcpSocket::new_v6()? };
    #[cfg(unix)]
    bind_to_network(std::os::fd::AsRawFd::as_raw_fd(&s));
    s.connect(addr).await
}

/// TCP_USER_TIMEOUT on an encrypted resolver's socket: a silently dead path fails
/// in seconds instead of minutes.
fn short_user_timeout(_s: &TcpStream) {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::fd::AsRawFd;
        let v = ENCRYPTED_USER_TIMEOUT_MS;
        unsafe {
            libc::setsockopt(
                _s.as_raw_fd(),
                libc::IPPROTO_TCP,
                libc::TCP_USER_TIMEOUT,
                (&v as *const libc::c_uint).cast(),
                std::mem::size_of_val(&v) as libc::socklen_t,
            );
        }
    }
}

/// The longest DNS message (RFC 1035 over TCP, RFC 8484).
const MAX_MESSAGE: usize = 65_535;

/// Whether `r` is an answer (QR set) to the question of `q`, as UDP and TCP answers are checked
/// (DoH and DoT answers used to be taken as they came).
fn answers(q: &[u8], r: &[u8]) -> bool {
    r.len() >= 12 && r[2] & 0x80 != 0 && same_question(q, r)
}

fn same_question(q: &[u8], r: &[u8]) -> bool {
    // Compare the question section: the name case-insensitively (resolvers may echo another
    // case), its type and class byte for byte.
    let Some(end) = question_end(q) else { return false };
    r.len() >= end && q[12..end - 4].eq_ignore_ascii_case(&r[12..end - 4]) && q[end - 4..end] == r[end - 4..end]
}

fn question_end(b: &[u8]) -> Option<usize> {
    let mut off = 12;
    loop {
        let l = *b.get(off)? as usize;
        off += 1 + l;
        if l == 0 {
            break;
        }
        if l > 63 {
            return None;
        }
    }
    (off + 4 <= b.len()).then_some(off + 4)
}

/// Queries sent again over UDP because no answer came in time (Diagnostics `dns_resent`: shows
/// whether the first resend at 0.7 s fires on a fast LAN resolver).
pub static UDP_RESENT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

async fn udp_exchange(server: SocketAddr, q: &[u8]) -> io::Result<Vec<u8>> {
    let bind: SocketAddr = if server.is_ipv4() { "0.0.0.0:0".parse().unwrap() } else { "[::]:0".parse().unwrap() };
    let sock = UdpSocket::bind(bind).await?;
    #[cfg(unix)]
    bind_to_network(std::os::fd::AsRawFd::as_raw_fd(&sock));
    sock.connect(server).await?;
    let orig = dns::id_of(q);
    let id = rand_u16();
    let mut msg = q.to_vec();
    dns::set_id(&mut msg, id);
    sock.send(&msg).await?;
    let start = tokio::time::Instant::now();
    let deadline = start + UDP_BUDGET;
    let mut resends = UDP_RESEND_MS.iter().map(|ms| start + Duration::from_millis(*ms));
    let mut next_resend = resends.next();
    // Room for any datagram (a 4 KB buffer would cut larger answers silently).
    let mut buf = vec![0u8; 65535];
    loop {
        let wake = next_resend.map_or(deadline, |r| r.min(deadline));
        let n = match tokio::time::timeout_at(wake, sock.recv(&mut buf)).await {
            Ok(r) => r?,
            Err(_) if tokio::time::Instant::now() >= deadline => return Err(io::Error::new(ErrorKind::TimedOut, "udp timeout")),
            Err(_) => {
                sock.send(&msg).await?;
                UDP_RESENT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                next_resend = resends.next();
                continue;
            }
        };
        let r = &buf[..n];
        if n < 12 || dns::id_of(r) != id || r[2] & 0x80 == 0 || !same_question(&msg, r) {
            continue; // stray or spoofed datagram
        }
        if r[2] & 0x02 != 0 {
            return tcp_exchange(server, q).await;
        }
        buf.truncate(n);
        dns::set_id(&mut buf, orig);
        return Ok(buf);
    }
}

async fn tcp_exchange(server: SocketAddr, q: &[u8]) -> io::Result<Vec<u8>> {
    let fut = async {
        let mut s = tcp_connect(server).await?;
        s.set_nodelay(true)?;
        // A random ID and the question checked, as over UDP.
        let orig = dns::id_of(q);
        let id = rand_u16();
        let mut msg = Vec::with_capacity(q.len() + 2);
        msg.extend_from_slice(&(q.len() as u16).to_be_bytes());
        msg.extend_from_slice(q);
        dns::set_id(&mut msg[2..], id);
        s.write_all(&msg).await?;
        let len = s.read_u16().await? as usize;
        let mut r = vec![0u8; len];
        s.read_exact(&mut r).await?;
        if dns::id_of(&r) != id || !answers(&msg[2..], &r) {
            return Err(io::Error::new(ErrorKind::InvalidData, "bad tcp response"));
        }
        dns::set_id(&mut r, orig);
        Ok(r)
    };
    tokio::time::timeout(TCP_TIMEOUT, fut).await.map_err(|_| io::Error::new(ErrorKind::TimedOut, "tcp timeout"))?
}

/// Idle time is measured on the boot clock: after the phone slept, a connection that looks a
/// few seconds old to the monotonic clock may have been dead for minutes (NAT timeout).
fn now_ms() -> u64 {
    crate::clock::boot_ms()
}

/// Marks the connection for replacement when the previous query was IDLE_CLOSE or more ago
/// (the idle timer may not have fired: it does not run while the phone sleeps).
fn touch(last_used: &AtomicU64, stale: &AtomicBool) {
    let now = now_ms();
    let prev = last_used.swap(now, Ordering::Relaxed);
    if prev != 0 && now.saturating_sub(prev) >= IDLE_CLOSE.as_millis() as u64 {
        stale.store(true, Ordering::Release);
    }
}

/// The next resolver address is tried this long after the previous one, while that one is still
/// trying (strictly one after another, a lost SYN or TLS hello would hold every lookup of the
/// phone for up to 5 s per address).
const NEXT_ADDRESS_AFTER: Duration = Duration::from_millis(250);
/// The first address once more, from a new port, if nothing has connected by then.
const BACKUP_DIAL_AFTER: Duration = Duration::from_millis(1000);

/// Two system lookups of resolvers' names at a time. A lookup given up (its timeout, a network
/// change) still holds its blocking thread until the system resolver returns, which can take
/// half a minute; the DNS thread has four of them, also used for app lookups and stats writes.
/// The second one keeps a lookup hung on a dying network from holding the next network's.
static NAME_LOOKUPS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);

async fn lookup_resolver(host: &str, port: u16) -> io::Result<Vec<SocketAddr>> {
    let permit = NAME_LOOKUPS.acquire().await.map_err(io::Error::other)?;
    let host = host.to_string();
    tokio::task::spawn_blocking(move || {
        let _held = permit;
        std::net::ToSocketAddrs::to_socket_addrs(&(host.as_str(), port)).map(|a| a.collect())
    })
    .await
    .map_err(io::Error::other)?
}

/// At most this many of a resolver's addresses are dialled for one connection (each is a task
/// and a socket: a name with dozens of addresses would start dozens of handshakes).
const MAX_DIAL_ADDRESSES: usize = 8;

/// How long a custom resolver's looked-up addresses are dialled again without a new lookup.
const NAME_KEPT_MS: u64 = 5 * 60 * 1000;

/// The addresses a custom resolver's name had when the system last looked it up (a resolver
/// without bootstrap addresses): a reconnect on the same network within a few minutes dials them
/// again without a new lookup, which holds a blocking thread and, when the system resolver hangs,
/// every reconnect behind it. Kept for the network they were looked up on, by the boot clock, and
/// forgotten on a network change and when none of them could be reached.
#[derive(Default)]
struct NameCache(Mutex<Option<NameEntry>>);

struct NameEntry {
    /// The network ([`Net::n`]) and the boot ms of the lookup.
    net: u64,
    at: u64,
    addrs: Arc<[SocketAddr]>,
}

impl NameCache {
    fn get(&self, net: u64) -> Option<Arc<[SocketAddr]>> {
        let g = self.0.lock();
        g.as_ref().filter(|e| e.net == net && now_ms().saturating_sub(e.at) < NAME_KEPT_MS).map(|e| e.addrs.clone())
    }

    fn put(&self, net: u64, addrs: Arc<[SocketAddr]>) {
        *self.0.lock() = Some(NameEntry { net, at: now_ms(), addrs });
    }

    fn clear(&self) {
        *self.0.lock() = None;
    }
}

/// The order a resolver's addresses are dialled in, each [`NEXT_ADDRESS_AFTER`] after the one
/// before: on a network with one family its addresses first, the
/// other's after them (still tried: the network's report can be wrong, and 464XLAT carries IPv4
/// on IPv6-only mobile networks); on both (or unknown) the families take turns, starting with
/// the list's first address, so a broken family costs one step, not one per address it has.
fn dial_order(addrs: &[SocketAddr], (v4, v6): (bool, bool)) -> Vec<SocketAddr> {
    let (fours, sixes): (Vec<SocketAddr>, Vec<SocketAddr>) = addrs.iter().partition(|a| a.is_ipv4());
    let (first, second) = match (v4, v6) {
        (true, false) => return fours.into_iter().chain(sixes).collect(),
        (false, true) => return sixes.into_iter().chain(fours).collect(),
        _ if addrs.first().is_some_and(|a| a.is_ipv6()) => (sixes, fours),
        _ => (fours, sixes),
    };
    let mut out = Vec::with_capacity(addrs.len());
    let (mut a, mut b) = (first.into_iter(), second.into_iter());
    loop {
        match (a.next(), b.next()) {
            (None, None) => return out,
            (x, y) => out.extend(x.into_iter().chain(y)),
        }
    }
}

/// The addresses one dial tries: in [`dial_order`], at most [`MAX_DIAL_ADDRESSES`] of them.
fn dial_addresses(addrs: &[SocketAddr], families: (bool, bool)) -> Vec<SocketAddr> {
    let mut out = dial_order(addrs, families);
    out.truncate(MAX_DIAL_ADDRESSES);
    out
}

fn sanitize_error(err: io::Error, host: &str) -> io::Error {
    let msg = err.to_string();
    let clean = crate::scrub_host(&msg, host);
    if clean == msg { err } else { io::Error::new(err.kind(), clean) }
}

/// A TLS connection to resolver `host`: at its bootstrap addresses, at the address it is written
/// as, or at the addresses the system looks up for it (kept in `names` for network `net`).
async fn tls_connect(
    host: &str,
    port: u16,
    bootstrap: &[IpAddr],
    families: (bool, bool),
    connector: &TlsConnector,
    names: &NameCache,
    net: u64,
) -> io::Result<TlsStream<TcpStream>> {
    // An IPv6 literal comes in brackets from a URL (`https://[2606:4700::1111]/dns-query`); the
    // lookup and the certificate check take the bare address.
    let host = host.strip_prefix('[').and_then(|h| h.strip_suffix(']')).unwrap_or(host);
    let literal = host.parse::<IpAddr>().ok();
    let looked_up = bootstrap.is_empty() && literal.is_none();
    let addrs: Arc<[SocketAddr]> = if !bootstrap.is_empty() {
        bootstrap.iter().map(|ip| SocketAddr::new(*ip, port)).collect()
    } else if let Some(ip) = literal {
        // Written as an address: nothing to look up (nor any wait behind a lookup that hangs).
        Arc::from([SocketAddr::new(ip, port)])
    } else if let Some(kept) = names.get(net) {
        kept
    } else {
        // The system's own lookup (a custom server without bootstrap addresses) is bounded like
        // the dial: every lookup of the phone waits behind it.
        let found: Arc<[SocketAddr]> = tokio::time::timeout(TLS_TIMEOUT, lookup_resolver(host, port))
            .await
            .map_err(|_| io::Error::new(ErrorKind::TimedOut, "resolver name lookup timeout"))?
            .map_err(|e| sanitize_error(e, host))?
            .into();
        if !found.is_empty() {
            names.put(net, found.clone());
        }
        found
    };
    let addrs = dial_addresses(&addrs, families);
    let name = ServerName::try_from(host.to_string()).map_err(|e| sanitize_error(io::Error::new(ErrorKind::InvalidInput, e), host))?;
    let Some(&first) = addrs.first() else { return Err(io::Error::new(ErrorKind::NotFound, "no address")) };
    let plan = addrs.iter().enumerate().map(|(i, a)| (NEXT_ADDRESS_AFTER * i as u32, *a)).chain(std::iter::once((BACKUP_DIAL_AFTER, first)));
    // The first handshake to finish wins; dropping the set closes the others.
    let mut attempts = tokio::task::JoinSet::new();
    for (delay, a) in plan {
        let (connector, name) = (connector.clone(), name.clone());
        attempts.spawn(async move {
            tokio::time::sleep(delay).await;
            let attempt = async {
                let tcp = tcp_connect(a).await?;
                tcp.set_nodelay(true)?;
                short_user_timeout(&tcp);
                connector.connect(name, tcp).await
            };
            tokio::time::timeout(TLS_TIMEOUT, attempt).await.unwrap_or_else(|_| Err(io::Error::new(ErrorKind::TimedOut, "tls connect timeout")))
        });
    }
    let mut last = io::Error::new(ErrorKind::NotFound, "no address");
    while let Some(r) = attempts.join_next().await {
        match r {
            Ok(Ok(s)) => return Ok(s),
            Ok(Err(e)) => last = e,
            Err(e) => last = io::Error::other(e),
        }
    }
    // None of them answered: the name is looked up again next time (it may have moved).
    if looked_up {
        names.clear();
    }
    Err(sanitize_error(last, host))
}

pub struct Doh {
    uri: hyper::Uri,
    host: String,
    port: u16,
    bootstrap: Vec<IpAddr>,
    connector: TlsConnector,
    /// The open connection. Held only for a moment, never across a wait: a network change and
    /// an idle close always reach it, also while a query dials.
    conn: Mutex<Option<DohConn>>,
    /// Held while a connection is dialled: queries that find none meanwhile wait for that one
    /// instead of dialling their own.
    dialing: tokio::sync::Mutex<()>,
    last_used: AtomicU64,
    watcher: Watcher,
    stale: AtomicBool,
    /// The network and boot ms of the last failed dial (0: none), see [`DIAL_FAILED_MS`].
    dial_failed: Mutex<(u64, u64)>,
    /// How many connections were made: the newest one's number (see [`Doh::forget`]).
    dials: AtomicU64,
    /// When a connection was last given up on for a server error (boot ms, 0: never).
    retired_at: AtomicU64,
    /// The screen is off: the connection goes as the last query on it ends.
    screen_off: AtomicBool,
    /// The current network (see [`Net`]).
    network: tokio::sync::watch::Sender<Net>,
    /// Queries waiting for an answer now.
    in_flight: std::sync::atomic::AtomicUsize,
    /// The addresses of the resolver's name (see [`NameCache`]).
    names: NameCache,
    /// How long the watcher waits between looks (`IDLE_CLOSE`; shorter in tests).
    idle_close: Duration,
}

/// An open DoH connection: its sender, its number and the network it was made on. Dropping it
/// stops the connection's task, so the socket goes at once instead of when the server gives up
/// on it.
struct DohConn {
    sender: SendRequest<Full<Bytes>>,
    task: tokio::task::AbortHandle,
    n: u64,
    net: u64,
    /// Set when the connection is retired: queries already on it are left to finish, and the
    /// connection ends by itself when the last of them has (nothing holds a sender after that).
    retired: bool,
}

impl Drop for DohConn {
    fn drop(&mut self) {
        if !self.retired {
            self.task.abort();
        }
    }
}

/// The idle watcher of one encrypted upstream. It is a task of the runtime that opened the
/// connection; when that runtime goes away (tunnel rebuilt, proxy stopped) the task dies with
/// it, so "is one running" is asked of the task itself, not of a flag it can no longer clear.
#[derive(Default)]
struct Watcher(Mutex<Option<tokio::task::JoinHandle<()>>>);

impl Watcher {
    /// Starts `task` unless a watcher is still alive.
    fn ensure<F: std::future::Future<Output = ()> + Send + 'static>(&self, task: impl FnOnce() -> F) {
        let mut g = self.0.lock();
        if g.as_ref().is_some_and(|h| !h.is_finished()) {
            return;
        }
        *g = Some(tokio::spawn(task()));
    }

    /// Stops the watcher from outside it (a connection closed by a query while the screen is off:
    /// nothing is left to time), when `nothing_left` says so, decided with the watcher's lock held
    /// as in [`Watcher::end_if`]: a connection dialled meanwhile keeps its watcher.
    fn stop_if(&self, nothing_left: impl FnOnce() -> bool) {
        let mut g = self.0.lock();
        if nothing_left()
            && let Some(h) = g.take()
        {
            h.abort();
        }
    }

    /// The watcher's own end: it goes when `nothing_left` says so, decided with the watcher's
    /// lock held. A connection dialled meanwhile is stored before it asks [`Watcher::ensure`]
    /// for a watcher, so either `nothing_left` sees it (the watcher goes on) or `ensure` comes
    /// after this and starts a new one: never a connection with no watcher. Returns whether
    /// the watcher ended.
    fn end_if(&self, nothing_left: impl FnOnce() -> bool) -> bool {
        let mut g = self.0.lock();
        if !nothing_left() {
            return false;
        }
        *g = None;
        true
    }
}

/// The current network's number ([`Net::n`]).
fn current_net(network: &tokio::sync::watch::Sender<Net>) -> u64 {
    network.borrow().n
}

/// True when no query came for `idle_ms` and none waits for an answer. Asked with the
/// connection locked: a query sets `last_used` and counts itself in flight before it takes the
/// connection, so one that came since the caller decided to look keeps it.
fn idle_for(last_used: &AtomicU64, in_flight: &std::sync::atomic::AtomicUsize, idle_ms: u64) -> bool {
    now_ms().saturating_sub(last_used.load(Ordering::Relaxed)) >= idle_ms && in_flight.load(Ordering::SeqCst) == 0
}

impl Doh {
    fn new(url: &str, bootstrap: &[IpAddr]) -> io::Result<Doh> {
        let uri: hyper::Uri = url.parse().map_err(|e| io::Error::new(ErrorKind::InvalidInput, format!("{e}")))?;
        let host = uri.host().ok_or_else(|| io::Error::new(ErrorKind::InvalidInput, "DoH URL without host"))?.to_string();
        let port = uri.port_u16().unwrap_or(443);
        Ok(Doh {
            uri,
            host,
            port,
            bootstrap: bootstrap.to_vec(),
            connector: TlsConnector::from(tls::client_config(&[b"h2"])),
            conn: Mutex::new(None),
            dialing: tokio::sync::Mutex::new(()),
            last_used: AtomicU64::new(0),
            watcher: Watcher::default(),
            stale: AtomicBool::new(false),
            dial_failed: Mutex::new((0, 0)),
            dials: AtomicU64::new(0),
            retired_at: AtomicU64::new(0),
            screen_off: AtomicBool::new(false),
            network: new_net(),
            in_flight: std::sync::atomic::AtomicUsize::new(0),
            names: NameCache::default(),
            idle_close: IDLE_CLOSE,
        })
    }

    /// The connection to use: its number (see [`Doh::forget`]), the network it was made on, its
    /// sender, and whether it was open already (not made for this query, or by one that was
    /// waiting with it).
    async fn sender(self: &Arc<Self>) -> io::Result<(u64, u64, SendRequest<Full<Bytes>>, bool)> {
        if let Some((n, on, s)) = self.usable() {
            return Ok((n, on, s, true));
        }
        let _dialing = self.dialing.lock().await;
        for _ in 0..3 {
            // Another query may have dialled while this one waited.
            if let Some((n, on, s)) = self.usable() {
                return Ok((n, on, s, false));
            }
            if dial_failed_recently(&self.dial_failed, &self.network) {
                return Err(io::Error::new(ErrorKind::NotConnected, DIAL_FAILED_RECENTLY));
            }
            let (on, dialed) = dial_on_this_network(&self.network, || async {
                let net = current_net(&self.network);
                let tls = tls_connect(&self.host, self.port, &self.bootstrap, families(&self.network), &self.connector, &self.names, net).await?;
                let handshake = hyper::client::conn::http2::handshake(TokioExecutor::new(), TokioIo::new(tls));
                match tokio::time::timeout(TLS_TIMEOUT, handshake).await {
                    Ok(r) => r.map_err(|e| io::Error::other(e.to_string())),
                    Err(_) => Err(io::Error::new(ErrorKind::TimedOut, "doh handshake timeout")),
                }
            })
            .await;
            let (on, (s, conn)) = match (on, dialed) {
                (Some(on), Ok(v)) => (on, v),
                (on, Err(e)) => {
                    if let Some(on) = on {
                        *self.dial_failed.lock() = (on, now_ms().max(1));
                    }
                    return Err(e);
                }
                (None, Ok(_)) => return Err(io::Error::new(ErrorKind::NotConnected, "moved to another network while connecting")),
            };
            *self.dial_failed.lock() = (0, 0);
            let task = tokio::spawn(async move {
                let _ = conn.await;
            });
            let n = self.dials.fetch_add(1, Ordering::Relaxed) + 1;
            // Stored before the network is looked at again: a change from now on finds it and
            // closes it, and one that came as the dial ended is seen below.
            *self.conn.lock() = Some(DohConn { sender: s.clone(), task: task.abort_handle(), n, net: on, retired: false });
            self.watch_idle();
            if on == current_net(&self.network) {
                return Ok((n, on, s, false));
            }
            // The network changed as the dial ended: the next round drops this connection and
            // dials on the new network.
        }
        Err(io::Error::new(ErrorKind::NotConnected, "moved to another network while connecting"))
    }

    /// The open connection if it can take a query: not to be replaced after a long idle (see
    /// [`touch`]), made on the current network, and not closed. One that cannot is dropped.
    fn usable(&self) -> Option<(u64, u64, SendRequest<Full<Bytes>>)> {
        let mut g = self.conn.lock();
        let replace = self.stale.swap(false, Ordering::AcqRel);
        if let Some(c) = g.as_ref()
            && !replace
            && c.net == current_net(&self.network)
            && !c.sender.is_closed()
        {
            return Some((c.n, c.net, c.sender.clone()));
        }
        *g = None;
        None
    }

    /// Drops connection number `n` after a query failed on it, unless it was replaced meanwhile
    /// (otherwise each of a burst of queries failing on one connection also drops the new one
    /// another has just made, and they redial one after another).
    fn forget(&self, n: u64) {
        let mut g = self.conn.lock();
        if g.as_ref().is_some_and(|c| c.n == n) {
            *g = None;
        }
    }

    /// Takes connection number `n` out of use for new queries without stopping it: the queries
    /// already on it (streams of one h2 connection) finish. Used when its server answered a
    /// query with an error that another connection to the same address may not give.
    fn retire(&self, n: u64) {
        let mut g = self.conn.lock();
        if g.as_ref().is_some_and(|c| c.n == n)
            && let Some(mut c) = g.take()
        {
            c.retired = true;
        }
    }

    /// Drops the connection after IDLE_CLOSE without queries; one timer per active period.
    fn watch_idle(self: &Arc<Self>) {
        let me = self.clone();
        self.watcher.ensure(move || async move {
            loop {
                tokio::time::sleep(idle_wait(&me.last_used, me.idle_close)).await;
                if me.close_if_idle(me.idle_close.as_millis() as u64) && me.watcher.end_if(|| me.conn.lock().is_none()) {
                    return;
                }
            }
        });
    }

    /// Closes the connection when it is idle (see [`idle_for`]); true when it was. A connection
    /// a query took meanwhile, or dialled anew, is kept.
    fn close_if_idle(&self, idle_ms: u64) -> bool {
        let mut g = self.conn.lock();
        if !idle_for(&self.last_used, &self.in_flight, idle_ms) {
            return false;
        }
        *g = None;
        true
    }

    async fn exchange(self: &Arc<Self>, q: &[u8]) -> io::Result<Vec<u8>> {
        self.ask(q).await
    }

    /// Closes the connection when no query is on it (the screen is off), and its idle timer.
    fn close_unused(&self) {
        if self.close_if_idle(0) {
            self.watcher.stop_if(|| self.conn.lock().is_none());
        }
    }

    /// One query on `s` (`body`: the query as sent); `status` gets the HTTP status when it was not
    /// 200.
    async fn send(&self, mut s: SendRequest<Full<Bytes>>, body: &Bytes, status: &AtomicU16) -> io::Result<Vec<u8>> {
        let req = hyper::Request::post(self.uri.clone())
            .header(hyper::header::CONTENT_TYPE, "application/dns-message")
            .header(hyper::header::ACCEPT, "application/dns-message")
            .body(Full::new(body.clone()))
            .map_err(io::Error::other)?;
        let resp = s.send_request(req).await.map_err(|e| io::Error::other(e.to_string()))?;
        if resp.status() != hyper::StatusCode::OK {
            status.store(resp.status().as_u16(), Ordering::Relaxed);
            return Err(io::Error::other(format!("doh status {}", resp.status())));
        }
        // No DNS message is longer (the body was read whole, however large).
        let body = http_body_util::Limited::new(resp.into_body(), MAX_MESSAGE);
        let b = body.collect().await.map_err(|e| io::Error::other(e.to_string()))?.to_bytes();
        Ok(b.to_vec())
    }

    async fn ask(self: &Arc<Self>, q: &[u8]) -> io::Result<Vec<u8>> {
        touch(&self.last_used, &self.stale);
        let close = || self.close_unused();
        let _querying = Querying::new(&self.in_flight, &self.screen_off, &close);
        let orig = dns::id_of(q);
        let mut msg = q.to_vec();
        dns::set_id(&mut msg, 0); // RFC 8484: ID 0 keeps HTTP caches effective
        let body = Bytes::from(msg.clone());
        let mut last = io::Error::other("doh failed");
        for _ in 0..2 {
            let (n, on, s, reused) = self.sender().await?;
            // The status the server answered with when it was not 200 (0 until then): the
            // connection works, but the answer is the server's own.
            let status = AtomicU16::new(0);
            let attempt = self.send(s, &body, &status);
            // On a connection that was open already, a query that gets no answer for a second
            // may be on a dead one: the connection takes no new queries, and the query is asked
            // on a new one too (this one is waited on as well: it may only be slow).
            // The race's new connection once it was asked there, and its status.
            let (second, status2) = (AtomicU64::new(0), AtomicU16::new(0));
            let attempt = async {
                if !reused {
                    return attempt.await;
                }
                raced(attempt, || {
                    self.retire(n);
                    async {
                        let (n2, _, s, _) = self.sender().await?;
                        second.store(n2, Ordering::Relaxed);
                        self.send(s, &body, &status2).await
                    }
                })
                .await
            };
            // A network change while it waits: asked again on the new network at once (the old
            // network's connection would hold it for its whole timeout; stopping that
            // connection's task does not fail a request already sent). A change since the
            // connection was made counts too: it may have come before this watch began.
            let mut moved = self.network.subscribe();
            let moved_already = moved.borrow_and_update().n != on;
            let answered = if moved_already {
                Ok(Err(io::Error::new(ErrorKind::ConnectionReset, "moved to another network")))
            } else {
                tokio::select! {
                    r = tokio::time::timeout(TLS_TIMEOUT, attempt) => r,
                    Ok(()) = moved.changed() => Ok(Err(io::Error::new(ErrorKind::ConnectionReset, "moved to another network"))),
                }
            };
            match answered {
                // The server's own answer, just not to this question: asking again would get the
                // same, so neither a retry nor a new connection.
                Ok(Ok(r)) if !answers(&msg, &r) => return Err(io::Error::new(ErrorKind::InvalidData, "doh answer to another question")),
                Ok(Ok(mut r)) => {
                    dns::set_id(&mut r, orig);
                    return Ok(r);
                }
                Ok(Err(e)) => last = e,
                Err(_) => last = io::Error::new(ErrorKind::TimedOut, "doh timeout"),
            }
            // A failure is judged on the connection that gave the server's own answer, the first
            // one's first; the race's new one, silent or failed without an answer, is not kept.
            let (n2, code2) = (second.load(Ordering::Relaxed), status2.load(Ordering::Relaxed));
            let (n, code) = match status.load(Ordering::Relaxed) {
                0 if n2 != 0 => (n2, code2),
                c => {
                    if n2 != 0 && code2 == 0 {
                        self.forget(n2);
                    }
                    (n, c)
                }
            };
            if code != 0 {
                // The server's own answer is the error to give (the race returns the first
                // connection's when both failed).
                last = io::Error::other(format!("doh status {code}"));
            }
            match code {
                0 => self.forget(n),
                // 421 asks for another connection (RFC 9110), and a server error may be one
                // frontend of many: this connection takes no new query, and the retry dials.
                // Queries already waiting on it are left to finish. Once per [`RETIRE_GAP_MS`]: a
                // server that keeps failing is not dialled again for every lookup, the error is
                // its answer.
                421 | 500..=599 if retire_allowed(&self.retired_at, now_ms()) => self.retire(n),
                421 | 500..=599 => return Err(last),
                // The server's answer to this query: asking again gets the same.
                _ => return Err(last),
            }
        }
        Err(last)
    }
}

struct DotConn {
    writer: tokio::sync::Mutex<WriteHalf<TlsStream<TcpStream>>>,
    pending: Mutex<HashMap<u16, oneshot::Sender<Vec<u8>>>>,
    dead: AtomicBool,
    /// Set when the connection is given up on while queries wait on it (a silent one, see
    /// [`raced`]): it takes no new ones, and is closed when the last of them leaves.
    retired: AtomicBool,
    /// The reader task: aborted to close the connection at once (screen off, replaced).
    reader: Mutex<Option<tokio::task::AbortHandle>>,
}

/// A query's place among the waiters of a DoT connection: given up when the query ends or is
/// dropped, and the connection is closed then if it was retired and nobody else waits on it.
struct Waiting {
    conn: Arc<DotConn>,
    id: u16,
}

impl Drop for Waiting {
    fn drop(&mut self) {
        let empty = {
            let mut p = self.conn.pending.lock();
            p.remove(&self.id);
            p.is_empty()
        };
        if empty && self.conn.retired.load(Ordering::Acquire) {
            self.conn.close();
        }
    }
}

impl DotConn {
    /// Marks it dead and stops its reader, which holds the socket open while it runs. Queries
    /// waiting on it fail at once (and are asked again on a new connection), not after their
    /// whole timeout.
    fn close(&self) {
        self.dead.store(true, Ordering::Release);
        if let Some(t) = self.reader.lock().take() {
            t.abort();
        }
        self.pending.lock().clear();
    }
}

/// Held by a DoT connection's reader task: however the task ends (the server closed, it was
/// aborted, or its runtime went away with a rebuilt tunnel, which drops the task without
/// running it to its end), the connection counts as dead and its waiters fail.
struct ReaderGone(Arc<DotConn>);

impl Drop for ReaderGone {
    fn drop(&mut self) {
        self.0.dead.store(true, Ordering::Release);
        self.0.pending.lock().clear();
    }
}

pub struct Dot {
    host: String,
    port: u16,
    bootstrap: Vec<IpAddr>,
    connector: TlsConnector,
    /// The open connection and the network it was made on. Held only for a moment, never
    /// across a wait: a network change and an idle close always reach it, also while a query
    /// dials.
    conn: Mutex<Option<(Arc<DotConn>, u64)>>,
    /// Held while a connection is dialled: queries that find none meanwhile wait for that one
    /// instead of dialling their own.
    dialing: tokio::sync::Mutex<()>,
    last_used: AtomicU64,
    watcher: Watcher,
    stale: AtomicBool,
    /// The network and boot ms of the last failed dial (0: none), see [`DIAL_FAILED_MS`].
    dial_failed: Mutex<(u64, u64)>,
    /// The screen is off: the connection goes as the last query on it ends.
    screen_off: AtomicBool,
    /// The current network (see [`Net`]).
    network: tokio::sync::watch::Sender<Net>,
    /// Queries waiting for an answer now.
    in_flight: std::sync::atomic::AtomicUsize,
    /// The addresses of the resolver's name (see [`NameCache`]).
    names: NameCache,
    /// How long the watcher waits between looks (`IDLE_CLOSE`; shorter in tests).
    idle_close: Duration,
}

impl Dot {
    fn new(host: &str, port: u16, bootstrap: &[IpAddr]) -> Dot {
        Dot {
            host: host.to_string(),
            port,
            bootstrap: bootstrap.to_vec(),
            connector: TlsConnector::from(tls::client_config(&[b"dot"])),
            conn: Mutex::new(None),
            dialing: tokio::sync::Mutex::new(()),
            last_used: AtomicU64::new(0),
            watcher: Watcher::default(),
            stale: AtomicBool::new(false),
            dial_failed: Mutex::new((0, 0)),
            screen_off: AtomicBool::new(false),
            network: new_net(),
            in_flight: std::sync::atomic::AtomicUsize::new(0),
            names: NameCache::default(),
            idle_close: IDLE_CLOSE,
        }
    }

    /// The connection to use and the network it was made on.
    #[cfg(test)]
    async fn conn(self: &Arc<Self>) -> io::Result<(Arc<DotConn>, u64)> {
        self.connect().await.map(|(c, on, _)| (c, on))
    }

    /// The connection to use, the network it was made on, and whether it was open already (not
    /// made for this query, or by one that was waiting with it).
    async fn connect(self: &Arc<Self>) -> io::Result<(Arc<DotConn>, u64, bool)> {
        if let Some((c, on)) = self.usable() {
            return Ok((c, on, true));
        }
        let _dialing = self.dialing.lock().await;
        for _ in 0..3 {
            // Another query may have dialled while this one waited.
            if let Some((c, on)) = self.usable() {
                return Ok((c, on, false));
            }
            if dial_failed_recently(&self.dial_failed, &self.network) {
                return Err(io::Error::new(ErrorKind::NotConnected, DIAL_FAILED_RECENTLY));
            }
            let (on, dialed) = dial_on_this_network(&self.network, || {
                tls_connect(&self.host, self.port, &self.bootstrap, families(&self.network), &self.connector, &self.names, current_net(&self.network))
            })
            .await;
            let (on, tls) = match (on, dialed) {
                (Some(on), Ok(t)) => (on, t),
                (on, Err(e)) => {
                    if let Some(on) = on {
                        *self.dial_failed.lock() = (on, now_ms().max(1));
                    }
                    return Err(e);
                }
                (None, Ok(_)) => return Err(io::Error::new(ErrorKind::NotConnected, "moved to another network while connecting")),
            };
            *self.dial_failed.lock() = (0, 0);
            let (mut reader, writer) = tokio::io::split(tls);
            let c = Arc::new(DotConn {
                writer: tokio::sync::Mutex::new(writer),
                pending: Mutex::new(HashMap::new()),
                dead: AtomicBool::new(false),
                retired: AtomicBool::new(false),
                reader: Mutex::new(None),
            });
            let gone = ReaderGone(c.clone());
            let task = tokio::spawn(async move {
                let rc = &gone.0;
                while let Ok(len) = reader.read_u16().await {
                    let mut buf = vec![0u8; len as usize];
                    if reader.read_exact(&mut buf).await.is_err() || buf.len() < 12 {
                        break;
                    }
                    if let Some(tx) = rc.pending.lock().remove(&dns::id_of(&buf)) {
                        let _ = tx.send(buf);
                    }
                }
            });
            *c.reader.lock() = Some(task.abort_handle());
            // Stored before the network is looked at again (as for DoH).
            let replaced = self.conn.lock().replace((c.clone(), on));
            if let Some((old, _)) = replaced {
                old.close();
            }
            self.watch_idle();
            if on == current_net(&self.network) {
                return Ok((c, on, false));
            }
        }
        Err(io::Error::new(ErrorKind::NotConnected, "moved to another network while connecting"))
    }

    /// The open connection if it can take a query: not to be replaced after a long idle (see
    /// [`touch`]), made on the current network, and alive. One that cannot (replaced, from
    /// another network, or dead: a write failed, a query timed out) is closed, as its reader may
    /// still hold the socket.
    fn usable(&self) -> Option<(Arc<DotConn>, u64)> {
        let mut g = self.conn.lock();
        let replace = self.stale.swap(false, Ordering::AcqRel);
        if let Some((c, net)) = g.as_ref()
            && !replace
            && *net == current_net(&self.network)
            && !c.dead.load(Ordering::Acquire)
        {
            return Some((c.clone(), *net));
        }
        if let Some((c, _)) = g.take() {
            c.close();
        }
        None
    }

    fn watch_idle(self: &Arc<Self>) {
        let me = self.clone();
        self.watcher.ensure(move || async move {
            loop {
                tokio::time::sleep(idle_wait(&me.last_used, me.idle_close)).await;
                if me.close_if_idle(me.idle_close.as_millis() as u64).await && me.watcher.end_if(|| me.conn.lock().is_none()) {
                    return;
                }
            }
        });
    }

    /// Takes the connection out when it is idle (see [`idle_for`]): None when it is not, else
    /// the connection there was, if any. A connection a query took meanwhile, or dialled anew,
    /// stays.
    fn take_if_idle(&self, idle_ms: u64) -> Option<Option<Arc<DotConn>>> {
        let mut g = self.conn.lock();
        if !idle_for(&self.last_used, &self.in_flight, idle_ms) {
            return None;
        }
        Some(g.take().map(|(c, _)| c))
    }

    /// Closes the connection when it is idle (see [`idle_for`]); true when it was.
    async fn close_if_idle(&self, idle_ms: u64) -> bool {
        struct CloseOnDrop(Arc<DotConn>);
        impl Drop for CloseOnDrop {
            fn drop(&mut self) {
                self.0.close();
            }
        }
        // Taken out first: the resolver is not held while the polite close waits. Guarded on drop
        // so aborting the watcher during shutdown (e.g. screen-off) still closes the socket and
        // stops its reader task.
        let Some(taken) = self.take_if_idle(idle_ms) else { return false };
        if let Some(c) = taken {
            let _guard = CloseOnDrop(c.clone());
            // A polite close first (bounded: a stuck write holds the writer), then
            // the reader stops and waiters fail.
            let _ = tokio::time::timeout(Duration::from_secs(1), async { c.writer.lock().await.shutdown().await }).await;
        }
        true
    }

    async fn exchange(self: &Arc<Self>, q: &[u8]) -> io::Result<Vec<u8>> {
        self.ask(q).await
    }

    /// Closes the connection when no query waits on it (the screen is off), and its idle timer.
    fn close_unused(&self) {
        if let Some(taken) = self.take_if_idle(0) {
            if let Some(c) = taken {
                c.close();
            }
            self.watcher.stop_if(|| self.conn.lock().is_none());
        }
    }

    /// Takes `c` out of use for new queries; the ones waiting on it go on, and it is closed when
    /// the last of them has left (see [`Waiting`]).
    fn retire(&self, c: &Arc<DotConn>) {
        c.retired.store(true, Ordering::Release);
        let mut g = self.conn.lock();
        if g.as_ref().is_some_and(|(open, _)| Arc::ptr_eq(open, c)) {
            g.take();
        }
    }

    /// The query on `c`: written, and its answer waited for (as the server sent it, with the
    /// ID it was asked under).
    async fn ask_on(&self, c: &Arc<DotConn>, q: &[u8]) -> io::Result<Vec<u8>> {
        let (tx, rx) = oneshot::channel();
        let id = {
            let mut p = c.pending.lock();
            // Closed since it was handed out (its waiters were failed before this one came): a
            // new connection, not a 5 s wait on one nobody reads.
            if c.dead.load(Ordering::Acquire) {
                return Err(io::Error::new(ErrorKind::ConnectionReset, "dot connection closed"));
            }
            let mut id = rand_u16();
            while p.contains_key(&id) {
                id = rand_u16();
            }
            p.insert(id, tx);
            id
        };
        let _waiting = Waiting { conn: c.clone(), id };
        let mut msg = Vec::with_capacity(q.len() + 2);
        msg.extend_from_slice(&(q.len() as u16).to_be_bytes());
        msg.extend_from_slice(q);
        dns::set_id(&mut msg[2..], id);
        // A query dropped while its write waits (the race's other branch won, the network
        // changed) may leave half a message on the stream: the connection is closed then.
        struct CloseUnlessWritten<'a>(&'a DotConn, bool);
        impl Drop for CloseUnlessWritten<'_> {
            fn drop(&mut self) {
                if !self.1 {
                    self.0.close();
                }
            }
        }
        // Bounded: a connection the server stopped reading would hold the writer, and every
        // query behind it, until TCP gives up.
        let write = async {
            let mut w = c.writer.lock().await;
            // Armed once this query writes: one dropped while it waits for the writer wrote nothing.
            let mut writing = CloseUnlessWritten(c, false);
            let r = w.write_all(&msg).await;
            writing.1 = true;
            r
        };
        let sent = match tokio::time::timeout(TLS_TIMEOUT, write).await {
            Ok(r) => r,
            Err(_) => Err(io::Error::new(ErrorKind::TimedOut, "dot write timeout")),
        };
        if let Err(e) = sent {
            // Its stream may hold half a message now: closed, and its other waiters fail.
            c.close();
            return Err(e);
        }
        match tokio::time::timeout(TLS_TIMEOUT, rx).await {
            Ok(Ok(r)) => Ok(r),
            Ok(Err(_)) => Err(io::Error::new(ErrorKind::ConnectionReset, "dot connection closed")),
            Err(_) => {
                // A connection that let a query time out is taken for dead: the retry dials a new
                // one instead of reusing the same silent one, and the queries waiting on it go
                // there too.
                c.close();
                Err(io::Error::new(ErrorKind::TimedOut, "dot timeout"))
            }
        }
    }

    async fn ask(self: &Arc<Self>, q: &[u8]) -> io::Result<Vec<u8>> {
        touch(&self.last_used, &self.stale);
        let close = || self.close_unused();
        let _querying = Querying::new(&self.in_flight, &self.screen_off, &close);
        let orig = dns::id_of(q);
        let mut last = io::Error::other("dot failed");
        for _ in 0..2 {
            let (c, on, reused) = self.connect().await?;
            // A network change while it waits: asked again on the new network at once, as for
            // DoH. A change since the connection was made counts too.
            let mut moved = self.network.subscribe();
            let moved_already = moved.borrow_and_update().n != on;
            if moved_already {
                c.close();
                last = io::Error::new(ErrorKind::ConnectionReset, "moved to another network");
                continue;
            }
            let attempt = async {
                if !reused {
                    return self.ask_on(&c, q).await;
                }
                // As for DoH: a query on a connection that was open already, with no answer for a
                // second, is asked on a new one too; the old one is waited on as well.
                raced(self.ask_on(&c, q), || {
                    self.retire(&c);
                    async {
                        let (fresh, _, _) = self.connect().await?;
                        self.ask_on(&fresh, q).await
                    }
                })
                .await
            };
            let answered = tokio::select! {
                r = attempt => r,
                Ok(()) = moved.changed() => {
                    // The old network's connection: closed, so its other waiters move too.
                    c.close();
                    Err(io::Error::new(ErrorKind::ConnectionReset, "moved to another network"))
                }
            };
            match answered {
                // As for DoH: not asked again, the connection kept.
                Ok(r) if !answers(q, &r) => return Err(io::Error::new(ErrorKind::InvalidData, "dot answer to another question")),
                Ok(mut r) => {
                    dns::set_id(&mut r, orig);
                    return Ok(r);
                }
                Err(e) => last = e,
            }
        }
        Err(last)
    }
}

#[cfg(test)]
impl Upstream {
    /// Whether the screen is off for an encrypted resolver (see [`Upstream::set_screen_off`]).
    pub(crate) fn screen_is_off(&self) -> bool {
        match self {
            Upstream::System => false,
            Upstream::Doh(d) => d.screen_off.load(Ordering::Relaxed),
            Upstream::Dot(d) => d.screen_off.load(Ordering::Relaxed),
        }
    }

    /// Whether an encrypted resolver holds a connection now.
    pub(crate) fn has_connection(&self) -> bool {
        match self {
            Upstream::System => false,
            Upstream::Doh(d) => d.conn.lock().is_some(),
            Upstream::Dot(d) => d.conn.lock().is_some(),
        }
    }

    /// Whether an encrypted resolver's idle watcher (its timer) is still running.
    pub(crate) fn idle_timer_running(&self) -> bool {
        let w = match self {
            Upstream::System => return false,
            Upstream::Doh(d) => &d.watcher,
            Upstream::Dot(d) => &d.watcher,
        };
        w.0.lock().as_ref().is_some_and(|h| !h.is_finished())
    }

    /// How many connections a DoH resolver has made (0 for the others).
    pub(crate) fn dials(&self) -> u64 {
        match self {
            Upstream::Doh(d) => d.dials.load(Ordering::Relaxed),
            _ => 0,
        }
    }

    /// The number of the network the encrypted resolver's connections belong to (0 for the
    /// others): it changes whenever they are closed for a network change.
    pub(crate) fn network_number(&self) -> u64 {
        match self {
            Upstream::System => 0,
            Upstream::Doh(d) => current_net(&d.network),
            Upstream::Dot(d) => current_net(&d.network),
        }
    }

    /// When the encrypted resolver's last dial failed (now_ms; 0: none).
    pub(crate) fn dial_failed_at(&self) -> u64 {
        match self {
            Upstream::System => 0,
            Upstream::Doh(d) => d.dial_failed.lock().1,
            Upstream::Dot(d) => d.dial_failed.lock().1,
        }
    }
}

/// Test helpers for other modules.
#[cfg(test)]
pub(crate) mod testing {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    /// A DoH resolver on this machine answering every query with A `addr` (TTL 300; None: no
    /// records), trusted by the returned upstream alone, and the number of queries it got.
    pub(crate) async fn doh_answering(addr: Option<[u8; 4]>) -> (Upstream, Arc<AtomicUsize>) {
        let ck = rcgen::generate_simple_self_signed(vec!["dns.test".into()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let mut server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        server.alpn_protocols = vec![b"h2".to_vec()];
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l.local_addr().unwrap().port();
        let hits = Arc::new(AtomicUsize::new(0));
        let h = hits.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let (a, h) = (acceptor.clone(), h.clone());
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                        let h = h.clone();
                        async move {
                            let q = req.into_body().collect().await?.to_bytes().to_vec();
                            h.fetch_add(1, Ordering::SeqCst);
                            let p = dns::parse_query(&q).unwrap();
                            let r = match addr {
                                Some(a) => {
                                    let mut r = dns::blocked_response(&q, &p, dns::BlockMode::NullIp, 300);
                                    let l = r.len();
                                    let at = if p.edns { l - 11 - 4 } else { l - 4 };
                                    r[at..at + 4].copy_from_slice(&a);
                                    r
                                }
                                None => dns::error_response(&q, &p, dns::RCODE_NOERROR),
                            };
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let mut client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        client.alpn_protocols = vec![b"h2".to_vec()];
        let mut doh = Doh::new(&format!("https://dns.test:{port}/dns-query"), &["127.0.0.1".parse().unwrap()]).unwrap();
        doh.connector = TlsConnector::from(Arc::new(client));
        (Upstream::Doh(Arc::new(doh)), hits)
    }

    /// A DoT resolver configured with `host` that connects to a local TLS server presenting a
    /// certificate for `other.example`, triggering a `rustls` name-mismatch error.
    pub(crate) async fn dot_mismatched_cert(host: &str) -> Upstream {
        let ck = rcgen::generate_simple_self_signed(vec!["other.example".into()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let _ = a.accept(s).await;
                });
            }
        });
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let mut dot = Dot::new(host, port, &["127.0.0.1".parse().unwrap()]);
        dot.connector = TlsConnector::from(Arc::new(client));
        Upstream::Dot(Arc::new(dot))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What the 64 KB zeroed receive buffer costs per upstream query, next to a whole UDP
    /// exchange with a local resolver, on the cores the DNS thread runs on. Run on an Android
    /// device (`cargo ndk … test -p dnsengine --release --no-run`, push the binary, then
    /// `<binary> --ignored receive_buffer_cost --nocapture`).
    #[tokio::test(flavor = "current_thread")]
    #[ignore]
    async fn receive_buffer_cost() {
        let cpus = crate::cpu::pin_current_thread_to_efficiency_cores();
        const N: u32 = 20_000;
        let t = std::time::Instant::now();
        for _ in 0..N {
            std::hint::black_box(vec![0u8; 65535]);
        }
        let zeroed = t.elapsed().as_secs_f64() * 1e6 / N as f64;
        let t = std::time::Instant::now();
        for _ in 0..N {
            std::hint::black_box(Vec::<u8>::with_capacity(65535));
        }
        let reserved = t.elapsed().as_secs_f64() * 1e6 / N as f64;
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let mut r = buf[..n].to_vec();
                r[2] |= 0x80;
                server.send_to(&r, from).await.unwrap();
            }
        });
        let q = dns::build_query(0x4242, "example.com", dns::TYPE_A);
        const M: u32 = 2_000;
        let t = std::time::Instant::now();
        for _ in 0..M {
            udp_exchange(addr, &q).await.unwrap();
        }
        let exchange = t.elapsed().as_secs_f64() * 1e6 / M as f64;
        println!(
            "receive buffer cost on cpus {cpus:?}: zeroed 64 KB buffer {zeroed:.2} us, reserved only {reserved:.2} us, whole local exchange {exchange:.1} us"
        );
    }

    /// A resolver that ignores the first copy of every query: the resend must get through.
    #[tokio::test]
    async fn resends_lost_query() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let mut seen = 0;
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                seen += 1;
                if seen == 1 {
                    continue;
                }
                let mut r = buf[..n].to_vec();
                r[2] |= 0x80;
                server.send_to(&r, from).await.unwrap();
            }
        });
        let q = dns::build_query(0x4242, "example.com", dns::TYPE_A);
        let t0 = std::time::Instant::now();
        let resent = UDP_RESENT.load(std::sync::atomic::Ordering::Relaxed);
        let r = udp_exchange(addr, &q).await.unwrap();
        assert_eq!(dns::id_of(&r), 0x4242);
        let ms = t0.elapsed().as_millis();
        assert!((600..1400).contains(&ms), "answered after the first resend, took {ms} ms");
        // Counted (other tests running at the same time may add theirs).
        assert!(UDP_RESENT.load(std::sync::atomic::Ordering::Relaxed) > resent);
    }

    /// A datagram bigger than 4 KB arrives whole.
    #[tokio::test]
    async fn big_answers_arrive_whole() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let (n, from) = server.recv_from(&mut buf).await.unwrap();
            let mut r = buf[..n].to_vec();
            r[2] |= 0x80;
            r.resize(5000, 7);
            server.send_to(&r, from).await.unwrap();
        });
        let q = dns::build_query(0x5151, "big.test", dns::TYPE_A);
        assert_eq!(udp_exchange(addr, &q).await.unwrap().len(), 5000);
    }

    /// One server's SERVFAIL does not win over the other server's answer.
    #[tokio::test]
    async fn servfail_does_not_win_the_race() {
        let bad = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let good = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let (ba, ga) = (bad.local_addr().unwrap(), good.local_addr().unwrap());
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = bad.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                bad.send_to(&dns::error_response(&buf[..n], &q, dns::RCODE_SERVFAIL), from).await.unwrap();
            }
        });
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = good.recv_from(&mut buf).await.unwrap();
                tokio::time::sleep(Duration::from_millis(50)).await;
                let mut r = buf[..n].to_vec();
                r[2] |= 0x80;
                good.send_to(&r, from).await.unwrap();
            }
        });
        let q = dns::build_query(0x5252, "x.test", dns::TYPE_A);
        let r = system_exchange(&[ba, ga], &q).await.unwrap();
        assert_eq!(dns::rcode_of(&r), dns::RCODE_NOERROR);
    }

    /// A local resolver that answers SERVFAIL (`Some(rcode)`), answers properly (`None`), or
    /// never answers (`Some(0)`).
    async fn resolver(answer: Option<u8>) -> SocketAddr {
        let s = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let a = s.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = s.recv_from(&mut buf).await.unwrap();
                let r = match answer {
                    Some(0) => continue,
                    Some(rcode) => dns::error_response(&buf[..n], &dns::parse_query(&buf[..n]).unwrap(), rcode),
                    None => {
                        let mut r = buf[..n].to_vec();
                        r[2] |= 0x80;
                        r
                    }
                };
                s.send_to(&r, from).await.unwrap();
            }
        });
        a
    }

    /// The network's third resolver answers when the first two fail, at once (no waiting for
    /// the stagger), and is asked first afterwards.
    #[tokio::test]
    async fn third_server_is_asked_when_two_fail() {
        let servers = [resolver(Some(dns::RCODE_SERVFAIL)).await, resolver(Some(dns::RCODE_REFUSED)).await, resolver(None).await];
        let q = dns::build_query(0x5353, "third.test", dns::TYPE_A);
        let t0 = std::time::Instant::now();
        let r = system_exchange(&servers, &q).await.unwrap();
        assert_eq!(dns::rcode_of(&r), dns::RCODE_NOERROR, "the third resolver's answer");
        assert!(t0.elapsed() < SECOND_SERVER_AFTER, "took {:?}", t0.elapsed());
        assert_eq!(*PREFERRED.lock(), (servers_key(&servers), 2));
    }

    /// Two resolvers that never answer (an IPv6 pair on a network without IPv6) before a working
    /// one: the third is asked a second after the second, well inside one server's budget.
    #[tokio::test]
    async fn third_server_answers_when_two_are_silent() {
        let servers = [resolver(Some(0)).await, resolver(Some(0)).await, resolver(None).await];
        let q = dns::build_query(0x5454, "silent.test", dns::TYPE_A);
        let t0 = std::time::Instant::now();
        let r = system_exchange(&servers, &q).await.unwrap();
        assert_eq!(dns::rcode_of(&r), dns::RCODE_NOERROR);
        let took = t0.elapsed();
        assert!(took >= SECOND_SERVER_AFTER * 2 && took < SECOND_SERVER_AFTER * 3, "took {took:?}");
        // Asked first from now on: the next lookup costs no stagger.
        let t1 = std::time::Instant::now();
        system_exchange(&servers, &dns::build_query(0x5455, "silent.test", dns::TYPE_A)).await.unwrap();
        assert!(t1.elapsed() < SECOND_SERVER_AFTER, "took {:?}", t1.elapsed());
    }

    /// When every resolver fails, a server's own failure answer is returned (not a timeout).
    #[tokio::test]
    async fn every_server_failing_returns_a_failure_answer() {
        let servers = [resolver(Some(dns::RCODE_SERVFAIL)).await, resolver(Some(dns::RCODE_SERVFAIL)).await, resolver(Some(dns::RCODE_REFUSED)).await];
        let q = dns::build_query(0x5656, "fail.test", dns::TYPE_A);
        let r = system_exchange(&servers, &q).await.unwrap();
        assert!(server_failed(&r));
    }

    /// An unreachable encrypted resolver fails all waiting queries within about one dial
    /// time, not one dial each.
    #[tokio::test]
    async fn unreachable_doh_fails_fast() {
        let doh = Arc::new(Doh::new("https://dns.test/dns-query", &["192.0.2.1".parse().unwrap()]).unwrap());
        let q = dns::build_query(1, "a.test", dns::TYPE_A);
        let t0 = std::time::Instant::now();
        let mut tasks = Vec::new();
        for _ in 0..10 {
            let (d, q) = (doh.clone(), q.clone());
            tasks.push(tokio::spawn(async move { d.exchange(&q).await }));
        }
        for t in tasks {
            assert!(t.await.unwrap().is_err());
        }
        assert!(t0.elapsed() < Duration::from_secs(8), "took {:?}", t0.elapsed());
    }

    /// A dial that failed on the old network does not refuse lookups on the new one: after a
    /// network change the next lookup dials again at once.
    #[tokio::test]
    async fn a_network_change_forgets_a_failed_dial() {
        let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let local: [IpAddr; 1] = ["127.0.0.1".parse().unwrap()];
        let doh = Upstream::Doh(Arc::new(Doh::new(&format!("https://dns.test:{port}/dns-query"), &local).unwrap()));
        let dot = Upstream::Dot(Arc::new(Dot::new("dns.test", port, &local)));
        let q = dns::build_query(7, "a.test", dns::TYPE_A);
        for u in [doh, dot] {
            let first = u.exchange(&[], &q).await.unwrap_err();
            assert_ne!(first.to_string(), DIAL_FAILED_RECENTLY);
            assert_eq!(u.exchange(&[], &q).await.unwrap_err().to_string(), DIAL_FAILED_RECENTLY, "{}", u.describe());
            u.reset_connections(true);
            let after = u.exchange(&[], &q).await.unwrap_err();
            assert_ne!(after.to_string(), DIAL_FAILED_RECENTLY, "{}: refused without a dial after the reset", u.describe());
        }
    }

    /// On an IPv6-only network the IPv6 bootstrap address is dialled
    /// first (it waited a quarter second behind every IPv4 one listed before it), on an
    /// IPv4-only network the IPv4 ones, and on both the families take turns.
    #[tokio::test]
    async fn the_networks_family_is_dialled_first() {
        // The order itself needs no network: checked before the test that may find no IPv6.
        assert_eq!(dial_order(&[a("192.0.2.1"), a("192.0.2.2"), a("::1"), a("::2")], (true, true)), [a("192.0.2.1"), a("::1"), a("192.0.2.2"), a("::2")]);
        assert_eq!(dial_order(&[a("::1"), a("192.0.2.1"), a("192.0.2.2")], (true, true)), [a("::1"), a("192.0.2.1"), a("192.0.2.2")]);
        assert_eq!(dial_order(&[a("::1"), a("192.0.2.1")], (true, false)), [a("192.0.2.1"), a("::1")]);
        assert_eq!(dial_order(&[a("192.0.2.1"), a("::1")], (false, false)), [a("192.0.2.1"), a("::1")]);
        let ck = rcgen::generate_simple_self_signed(vec!["dns.test".into()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let Ok(l) = tokio::net::TcpListener::bind("[::1]:0").await else { return }; // no IPv6 here
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    if let Ok(mut t) = a.accept(s).await {
                        let _ = t.read_u8().await;
                    }
                });
            }
        });
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let connector = TlsConnector::from(Arc::new(client));
        // Two IPv4 addresses that swallow the SYN, then the server's IPv6 one.
        let bootstrap: [IpAddr; 3] = ["192.0.2.1".parse().unwrap(), "192.0.2.2".parse().unwrap(), "::1".parse().unwrap()];
        let t0 = std::time::Instant::now();
        tls_connect("dns.test", port, &bootstrap, (false, true), &connector, &NameCache::default(), 0).await.unwrap();
        assert!(t0.elapsed() < NEXT_ADDRESS_AFTER, "IPv6-only network: took {:?}", t0.elapsed());
        let t0 = std::time::Instant::now();
        tls_connect("dns.test", port, &bootstrap, (true, true), &connector, &NameCache::default(), 0).await.unwrap();
        let both = t0.elapsed();
        assert!(both >= NEXT_ADDRESS_AFTER && both < NEXT_ADDRESS_AFTER * 2, "both families take turns: took {both:?}");
    }

    fn a(ip: &str) -> SocketAddr {
        SocketAddr::new(ip.parse().unwrap(), 853)
    }

    /// A first resolver address that swallows the SYN costs a quarter second, not the
    /// whole 5 s attempt: the next address is dialled meanwhile and the first handshake wins.
    #[tokio::test]
    async fn dead_first_address_costs_a_quarter_second() {
        let ck = rcgen::generate_simple_self_signed(vec!["dns.test".into()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    if let Ok(mut t) = a.accept(s).await {
                        let _ = t.read_u8().await;
                    }
                });
            }
        });
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let connector = TlsConnector::from(Arc::new(client));
        let t0 = std::time::Instant::now();
        let bootstrap: [IpAddr; 2] = ["192.0.2.1".parse().unwrap(), "127.0.0.1".parse().unwrap()];
        tls_connect("dns.test", port, &bootstrap, (true, true), &connector, &NameCache::default(), 0).await.unwrap();
        assert!(t0.elapsed() < Duration::from_secs(1), "took {:?}", t0.elapsed());
    }

    /// Ten queries in flight on a DoH connection that dies all go to one new connection (no
    /// failure drops the connection another has just made).
    #[tokio::test]
    async fn a_dead_doh_connection_is_replaced_once() {
        let ck = rcgen::generate_simple_self_signed(vec!["dns.test".into()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let mut server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        server.alpn_protocols = vec![b"h2".to_vec()];
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l.local_addr().unwrap().port();
        let conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c2 = conns.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let (a, first) = (acceptor.clone(), c2.fetch_add(1, Ordering::SeqCst) == 0);
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    if first {
                        // Takes the queries, then the connection dies.
                        tokio::time::sleep(Duration::from_millis(300)).await;
                        return;
                    }
                    let svc = hyper::service::service_fn(|req: hyper::Request<hyper::body::Incoming>| async move {
                        let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                        r[2] |= 0x80;
                        Ok::<_, hyper::Error>(
                            hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                        )
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let mut client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        client.alpn_protocols = vec![b"h2".to_vec()];
        let mut doh = Doh::new(&format!("https://dns.test:{port}/dns-query"), &["127.0.0.1".parse().unwrap()]).unwrap();
        doh.connector = TlsConnector::from(Arc::new(client));
        let doh = Arc::new(doh);
        let mut tasks = Vec::new();
        for i in 0..10 {
            let d = doh.clone();
            tasks.push(tokio::spawn(async move { d.exchange(&dns::build_query(i, "a.test", dns::TYPE_A)).await }));
        }
        for t in tasks {
            t.await.unwrap().expect("answered on the new connection");
        }
        assert_eq!(conns.load(Ordering::SeqCst), 2);
    }

    /// A TLS server on `bind` with a self-signed certificate for `name` (a DNS name or an IP
    /// address), and a connector that trusts only that certificate.
    async fn tls_pair(bind: &str, name: &str, alpn: &[u8]) -> (tokio::net::TcpListener, tokio_rustls::TlsAcceptor, TlsConnector) {
        let ck = rcgen::generate_simple_self_signed(vec![name.to_string()]).unwrap();
        let cert = ck.cert.der().clone();
        let key = rustls_pki_types::PrivateKeyDer::try_from(ck.signing_key.serialize_der()).unwrap();
        let mut server = rustls::ServerConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.clone()], key)
            .unwrap();
        server.alpn_protocols = vec![alpn.to_vec()];
        let mut roots = rustls::RootCertStore::empty();
        roots.add(cert).unwrap();
        let mut client = rustls::ClientConfig::builder_with_provider(tls::provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        client.alpn_protocols = vec![alpn.to_vec()];
        let l = tokio::net::TcpListener::bind(bind).await.unwrap();
        (l, tokio_rustls::TlsAcceptor::from(Arc::new(server)), TlsConnector::from(Arc::new(client)))
    }

    /// A custom DoH address written with an IPv6 literal (`https://[::1]:port/dns-query`, no
    /// bootstrap addresses) is dialled at that address and its certificate checked against it.
    #[tokio::test]
    async fn doh_to_an_ipv6_literal() {
        let (l, acceptor, connector) = tls_pair("[::1]:0", "::1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let svc = hyper::service::service_fn(|req: hyper::Request<hyper::body::Incoming>| async move {
                        let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                        r[2] |= 0x80;
                        Ok::<_, hyper::Error>(
                            hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                        )
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let mut doh = Doh::new(&format!("https://[::1]:{port}/dns-query"), &[]).unwrap();
        doh.connector = connector;
        let r = Arc::new(doh).exchange(&dns::build_query(0x6006, "v6.test", dns::TYPE_AAAA)).await.expect("answered over the IPv6 literal");
        assert_eq!(dns::id_of(&r), 0x6006);
    }

    /// DoT to an IPv6 literal, given bare (`::1`, as the app sends it) or in brackets.
    #[tokio::test]
    async fn dot_to_an_ipv6_literal() {
        let (l, acceptor, connector) = tls_pair("[::1]:0", "::1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    while let Ok(n) = t.read_u16().await {
                        let mut m = vec![0u8; n as usize];
                        if t.read_exact(&mut m).await.is_err() {
                            return;
                        }
                        m[2] |= 0x80;
                        let mut out = n.to_be_bytes().to_vec();
                        out.extend_from_slice(&m);
                        let _ = t.write_all(&out).await;
                    }
                });
            }
        });
        for host in ["::1", "[::1]"] {
            let mut dot = Dot::new(host, port, &[]);
            dot.connector = connector.clone();
            let r = Arc::new(dot).exchange(&dns::build_query(0x6007, "v6.test", dns::TYPE_AAAA)).await.unwrap_or_else(|e| panic!("{host}: {e}"));
            assert_eq!(dns::id_of(&r), 0x6007);
        }
    }

    /// An encrypted resolver's answer is used only when it is an answer (QR set) to the question
    /// asked and fits a DNS message (64 KB): as plain DNS over UDP and TCP already required. A
    /// broken resolver's answer to another name was cached under the asked one, and a DoH body
    /// was read whole, however large.
    #[tokio::test]
    async fn encrypted_answers_must_answer_the_question() {
        use std::sync::atomic::{AtomicU8, AtomicUsize};
        // 0: another name, 1: no QR bit, 2: 70,000 bytes, 3: a proper answer, 4: a format error
        // without the question (12 bytes).
        let mode = Arc::new(AtomicU8::new(0));
        let asked = Arc::new(AtomicUsize::new(0));
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let (m, n) = (mode.clone(), asked.clone());
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let (a, m, n) = (acceptor.clone(), m.clone(), n.clone());
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                        let (m, n) = (m.clone(), n.clone());
                        async move {
                            let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                            n.fetch_add(1, Ordering::SeqCst);
                            match m.load(Ordering::SeqCst) {
                                0 => {
                                    r[2] |= 0x80;
                                    r[13] ^= 0x01;
                                }
                                1 => {}
                                2 => {
                                    r[2] |= 0x80;
                                    r.resize(70_000, 0);
                                }
                                4 => {
                                    r.truncate(12);
                                    r[2] |= 0x80;
                                    r[3] = (r[3] & 0xf0) | 1;
                                    r[4..12].fill(0);
                                }
                                _ => r[2] |= 0x80,
                            }
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let mut doh = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        doh.connector = connector;
        let doh = Arc::new(doh);
        // A wrong answer is the server's answer, not a broken connection: asked once, the
        // connection kept (asking again would get the same answer at the cost of a new dial).
        for (m, what) in [(0, "an answer to another name"), (1, "a message without QR"), (4, "a format error without the question")] {
            mode.store(m, Ordering::SeqCst);
            let before = asked.load(Ordering::SeqCst);
            assert!(doh.exchange(&dns::build_query(0x5151, "q.test", dns::TYPE_A)).await.is_err(), "DoH took {what}");
            assert_eq!(asked.load(Ordering::SeqCst) - before, 1, "DoH asked again after {what}");
        }
        assert_eq!(doh.dials.load(Ordering::Relaxed), 1, "DoH dialled again after a wrong answer");
        mode.store(2, Ordering::SeqCst);
        assert!(doh.exchange(&dns::build_query(0x5151, "q.test", dns::TYPE_A)).await.is_err(), "DoH took a 70,000-byte body");
        mode.store(3, Ordering::SeqCst);
        doh.exchange(&dns::build_query(0x5151, "q.test", dns::TYPE_A)).await.expect("a proper answer");

        // DoT: the server answers another name, then properly; one query each, one connection.
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        let wrong = Arc::new(AtomicU8::new(1));
        let (dot_asked, conns) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let (w, n, c) = (wrong.clone(), dot_asked.clone(), conns.clone());
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let (a, w, n) = (acceptor.clone(), w.clone(), n.clone());
                c.fetch_add(1, Ordering::SeqCst);
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    while let Ok(len) = t.read_u16().await {
                        let mut m = vec![0u8; len as usize];
                        if t.read_exact(&mut m).await.is_err() {
                            return;
                        }
                        n.fetch_add(1, Ordering::SeqCst);
                        m[2] |= 0x80;
                        if w.load(Ordering::SeqCst) == 1 {
                            m[13] ^= 0x01;
                        }
                        let mut out = len.to_be_bytes().to_vec();
                        out.extend_from_slice(&m);
                        let _ = t.write_all(&out).await;
                    }
                });
            }
        });
        let mut dot = Dot::new("127.0.0.1", port, &[]);
        dot.connector = connector;
        let dot = Arc::new(dot);
        assert!(dot.exchange(&dns::build_query(0x5152, "q.test", dns::TYPE_A)).await.is_err(), "DoT took an answer to another name");
        assert_eq!(dot_asked.load(Ordering::SeqCst), 1, "DoT asked again after an answer to another name");
        wrong.store(0, Ordering::SeqCst);
        dot.exchange(&dns::build_query(0x5152, "q.test", dns::TYPE_A)).await.expect("DoT answers on after a wrong answer");
        assert_eq!(conns.load(Ordering::SeqCst), 1, "DoT dialled again after a wrong answer");
    }

    /// A DoT connection replaced by a new one (network change, a silent connection) is closed,
    /// not left open by its reader until the server gives up on it.
    #[tokio::test]
    async fn replaced_dot_connection_is_closed() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        let closed = Arc::new(tokio::sync::Notify::new());
        let c2 = closed.clone();
        tokio::spawn(async move {
            let mut first = true;
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let (a, closed, is_first) = (acceptor.clone(), c2.clone(), std::mem::replace(&mut first, false));
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    while let Ok(n) = t.read_u16().await {
                        let mut m = vec![0u8; n as usize];
                        if t.read_exact(&mut m).await.is_err() {
                            break;
                        }
                        m[2] |= 0x80;
                        let mut out = n.to_be_bytes().to_vec();
                        out.extend_from_slice(&m);
                        let _ = t.write_all(&out).await;
                    }
                    if is_first {
                        closed.notify_one();
                    }
                });
            }
        });
        let mut dot = Dot::new("127.0.0.1", port, &[]);
        dot.connector = connector;
        let dot = Arc::new(dot);
        dot.exchange(&dns::build_query(0x7001, "a.test", dns::TYPE_A)).await.unwrap();
        dot.stale.store(true, Ordering::Release);
        dot.exchange(&dns::build_query(0x7002, "b.test", dns::TYPE_A)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), closed.notified()).await.expect("the first connection was closed");
    }

    /// A network whose resolver has an IPv6 address (an IPv6-only network): plain DNS goes over
    /// an IPv6 socket, and over TCP when the answer is truncated.
    #[tokio::test]
    async fn system_resolver_over_ipv6() {
        let server = UdpSocket::bind("[::1]:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let tcp = tokio::net::TcpListener::bind(addr).await.unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let mut r = buf[..n].to_vec();
                r[2] |= 0x80 | 0x02; // truncated: ask again over TCP
                server.send_to(&r, from).await.unwrap();
            }
        });
        tokio::spawn(async move {
            let Ok((mut s, _)) = tcp.accept().await else { return };
            let n = s.read_u16().await.unwrap();
            let mut m = vec![0u8; n as usize];
            s.read_exact(&mut m).await.unwrap();
            m[2] |= 0x80;
            m.resize(1500, 0);
            let mut out = (m.len() as u16).to_be_bytes().to_vec();
            out.extend_from_slice(&m);
            s.write_all(&out).await.unwrap();
        });
        let q = dns::build_query(0x6008, "big6.test", dns::TYPE_AAAA);
        let r = system_exchange(&[addr], &q).await.unwrap();
        assert_eq!((dns::id_of(&r), r.len()), (0x6008, 1500));
    }

    /// A first server that never answers costs about a second: the second one is asked in
    /// parallel then, and preferred from then on for this server list.
    #[tokio::test]
    async fn second_server_raced() {
        let dead = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let live = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let (da, la) = (dead.local_addr().unwrap(), live.local_addr().unwrap());
        tokio::spawn(async move {
            let _keep = dead;
            std::future::pending::<()>().await;
        });
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = live.recv_from(&mut buf).await.unwrap();
                let mut r = buf[..n].to_vec();
                r[2] |= 0x80;
                live.send_to(&r, from).await.unwrap();
            }
        });
        let q = dns::build_query(0x4243, "example.com", dns::TYPE_A);
        let t0 = std::time::Instant::now();
        system_exchange(&[da, la], &q).await.unwrap();
        let ms = t0.elapsed().as_millis();
        assert!((900..1600).contains(&ms), "took {ms} ms");
        let t1 = std::time::Instant::now();
        system_exchange(&[da, la], &q).await.unwrap();
        assert!(t1.elapsed().as_millis() < 300, "the live server is asked first now");
    }

    /// The question's name compares case-insensitively (0x20 mixing), its type and class byte
    /// for byte: HTTPS (65) is not type 97, whose low byte is 'a' to an ASCII comparison.
    #[test]
    fn same_question_compares_the_type_exactly() {
        let q65 = dns::build_query(0x1234, "a.test", 65);
        let mut r97 = dns::build_query(0x1234, "a.test", 97);
        r97[2] |= 0x80;
        assert!(!same_question(&q65, &r97), "treated types 65 and 97 as equal");
        let mut upper = dns::build_query(0x1234, "A.TEST", 65);
        upper[2] |= 0x80;
        assert!(same_question(&q65, &upper), "the name is case-insensitive");
    }

    /// A TCP resolver that echoes the query back (QR clear) gave no answer.
    #[tokio::test]
    async fn tcp_exchange_rejects_a_reply_without_the_qr_bit() {
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = l.local_addr().unwrap();
        tokio::spawn(async move {
            let (mut s, _) = l.accept().await.unwrap();
            let n = s.read_u16().await.unwrap();
            let mut m = vec![0u8; n as usize];
            s.read_exact(&mut m).await.unwrap();
            let mut out = n.to_be_bytes().to_vec();
            out.extend_from_slice(&m);
            let _ = s.write_all(&out).await;
        });
        let q = dns::build_query(0x1234, "a.test", dns::TYPE_A);
        assert!(tcp_exchange(addr, &q).await.is_err(), "accepted a TCP reply without the QR bit");
    }
    /// A DoT server that echoes every query back as its answer after `delay`, counting the
    /// connections it accepted; a `silent` one reads queries and never answers.
    async fn dot_server(delay: Duration, silent: bool) -> (u16, TlsConnector, Arc<std::sync::atomic::AtomicUsize>) {
        dot_server_for("127.0.0.1", delay, silent).await
    }

    /// [`dot_server`] with a certificate for `name`.
    async fn dot_server_for(name: &str, delay: Duration, silent: bool) -> (u16, TlsConnector, Arc<std::sync::atomic::AtomicUsize>) {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", name, b"dot").await;
        let port = l.local_addr().unwrap().port();
        let conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c = conns.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                c.fetch_add(1, Ordering::SeqCst);
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let (mut r, w) = tokio::io::split(t);
                    let w = Arc::new(tokio::sync::Mutex::new(w));
                    while let Ok(n) = r.read_u16().await {
                        let mut m = vec![0u8; n as usize];
                        if r.read_exact(&mut m).await.is_err() {
                            return;
                        }
                        if silent {
                            continue;
                        }
                        let w = w.clone();
                        tokio::spawn(async move {
                            tokio::time::sleep(delay).await;
                            m[2] |= 0x80;
                            let mut out = n.to_be_bytes().to_vec();
                            out.extend_from_slice(&m);
                            let _ = w.lock().await.write_all(&out).await;
                        });
                    }
                });
            }
        });
        (port, connector, conns)
    }

    /// A DoH server answering every query (an echo with QR set) after `delay`, and the
    /// connections it accepted.
    async fn doh_server(delay: Duration) -> (u16, TlsConnector, Arc<std::sync::atomic::AtomicUsize>) {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c = conns.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                c.fetch_add(1, Ordering::SeqCst);
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| async move {
                        let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                        tokio::time::sleep(delay).await;
                        r[2] |= 0x80;
                        Ok::<_, hyper::Error>(
                            hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                        )
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        (port, connector, conns)
    }

    /// A dial still running on the old network when the phone moves is given up: its failure
    /// does not refuse lookups on the new network for 3 s, and nobody waits for it. The test
    /// server holds every connection made before `works` is set (the old network's), and
    /// answers the rest. The test goes on when the server has accepted a connection, never after
    /// a pause: `works` is set once the new network's first attempt is held, so only the backup
    /// attempt (a second later) can be answered.
    #[tokio::test]
    async fn a_dial_on_the_old_network_does_not_hold_the_new_one() {
        for dot in [false, true] {
            let alpn: &[u8] = if dot { b"dot" } else { b"h2" };
            let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", alpn).await;
            let port = l.local_addr().unwrap().port();
            let works = Arc::new(AtomicBool::new(false));
            let w = works.clone();
            let held = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let held_changed = Arc::new(tokio::sync::Notify::new());
            let (h, hc) = (held.clone(), held_changed.clone());
            tokio::spawn(async move {
                loop {
                    let Ok((s, _)) = l.accept().await else { return };
                    if !w.load(Ordering::SeqCst) {
                        h.fetch_add(1, Ordering::SeqCst);
                        hc.notify_one();
                        tokio::spawn(async move {
                            tokio::time::sleep(Duration::from_secs(20)).await;
                            drop(s);
                        });
                        continue;
                    }
                    let a = acceptor.clone();
                    tokio::spawn(async move {
                        let Ok(mut t) = a.accept(s).await else { return };
                        if dot {
                            while let Ok(n) = t.read_u16().await {
                                let mut m = vec![0u8; n as usize];
                                if t.read_exact(&mut m).await.is_err() {
                                    return;
                                }
                                m[2] |= 0x80;
                                let mut out = n.to_be_bytes().to_vec();
                                out.extend_from_slice(&m);
                                let _ = t.write_all(&out).await;
                            }
                            return;
                        }
                        let svc = hyper::service::service_fn(|req: hyper::Request<hyper::body::Incoming>| async move {
                            let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                            r[2] |= 0x80;
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                            )
                        });
                        let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                    });
                }
            });
            let up = if dot {
                let mut d = Dot::new("127.0.0.1", port, &[]);
                d.connector = connector;
                Arc::new(Upstream::Dot(Arc::new(d)))
            } else {
                let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
                d.connector = connector;
                Arc::new(Upstream::Doh(Arc::new(d)))
            };
            let t0 = std::time::Instant::now();
            let u = up.clone();
            let first = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7101, "a.test", dns::TYPE_A)).await });
            let wait_held = |n: usize| {
                let (held, changed) = (held.clone(), held_changed.clone());
                async move {
                    loop {
                        let changed = changed.notified();
                        if held.load(Ordering::SeqCst) >= n {
                            return;
                        }
                        changed.await;
                    }
                }
            };
            // The old network's dial is in flight; the phone moves, and the new network carries
            // traffic once its first attempt is held.
            wait_held(1).await;
            up.reset_connections(true);
            let u = up.clone();
            let second = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7102, "b.test", dns::TYPE_A)).await });
            wait_held(2).await;
            works.store(true, Ordering::SeqCst);
            let r = second.await.unwrap();
            let took = t0.elapsed();
            assert!(r.is_ok(), "{}: the new network's lookup failed after {took:?}: {:?}", up.describe(), r.err());
            // Behind the old dial it would wait for that dial's whole attempt.
            assert!(took < TLS_TIMEOUT, "{}: took {took:?}", up.describe());
            assert!(first.await.unwrap().is_ok(), "{}: the lookup asked during the move", up.describe());
        }
    }

    /// Closing a DoT connection fails the queries waiting on it at once (they waited their
    /// whole 5 s before).
    #[tokio::test]
    async fn closing_a_dot_connection_fails_its_waiters_at_once() {
        let (port, connector, _) = dot_server(Duration::ZERO, true).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        let (c, _) = d.conn().await.unwrap();
        let (tx, rx) = oneshot::channel();
        c.pending.lock().insert(1, tx);
        c.close();
        assert!(tokio::time::timeout(Duration::from_millis(500), rx).await.expect("the waiter is still waiting").is_err());
    }

    /// A DoT connection whose reader died with its runtime (the tunnel was rebuilt) counts as
    /// dead: the next query dials a new one instead of writing to it.
    #[test]
    fn a_dot_reader_gone_with_its_runtime_marks_the_connection_dead() {
        let main = tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
        let (port, connector, _) = main.block_on(dot_server(Duration::ZERO, false));
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        let old = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        old.block_on(d.exchange(&dns::build_query(0x7201, "a.test", dns::TYPE_A))).unwrap();
        drop(old);
        let (c, _) = d.conn.lock().clone().expect("a cached connection");
        assert!(c.dead.load(Ordering::Acquire), "the connection outlived its reader");
    }

    /// The screen going off closes a connection no query is on, not one with a query in flight
    /// (idle was judged by the query's start: a 2 s answer was cut off and asked again); that one
    /// goes as its query ends.
    #[tokio::test]
    async fn screen_off_keeps_a_connection_with_a_query_in_flight() {
        let slow = Duration::from_millis(2600);
        let (port, connector, conns) = dot_server(slow, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let dot = Arc::new(Upstream::Dot(Arc::new(d)));
        let (port, connector, doh_conns) = doh_server(slow).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let doh = Arc::new(Upstream::Doh(Arc::new(d)));
        for (up, conns) in [(dot, conns), (doh, doh_conns)] {
            let t0 = std::time::Instant::now();
            let u = up.clone();
            let q = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7301, "slow.test", dns::TYPE_A)).await });
            tokio::time::sleep(Duration::from_millis(2200)).await;
            up.set_screen_off(true);
            assert!(up.has_connection(), "{}: closed under the query", up.describe());
            assert!(q.await.unwrap().is_ok(), "{}", up.describe());
            assert!(!up.has_connection(), "{}: kept after its query with the screen off", up.describe());
            assert!(t0.elapsed() < Duration::from_millis(4000), "{}: took {:?}", up.describe(), t0.elapsed());
            assert_eq!(conns.load(Ordering::SeqCst), 1, "{}: the connection was closed under the query", up.describe());
        }
    }
    /// A TLS server for DoH or DoT that holds every connection made while `works` is false (an
    /// old network's), and answers those made later; the connections it accepted.
    async fn held_until_works(dot: bool, works: Arc<AtomicBool>) -> (u16, TlsConnector, Arc<std::sync::atomic::AtomicUsize>) {
        let alpn: &[u8] = if dot { b"dot" } else { b"h2" };
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", alpn).await;
        let port = l.local_addr().unwrap().port();
        let conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c = conns.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                c.fetch_add(1, Ordering::SeqCst);
                if !works.load(Ordering::SeqCst) {
                    tokio::spawn(async move {
                        tokio::time::sleep(Duration::from_secs(20)).await;
                        drop(s);
                    });
                    continue;
                }
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    if dot {
                        while let Ok(n) = t.read_u16().await {
                            let mut m = vec![0u8; n as usize];
                            if t.read_exact(&mut m).await.is_err() {
                                return;
                            }
                            m[2] |= 0x80;
                            let mut out = n.to_be_bytes().to_vec();
                            out.extend_from_slice(&m);
                            let _ = t.write_all(&out).await;
                        }
                        return;
                    }
                    let svc = hyper::service::service_fn(|req: hyper::Request<hyper::body::Incoming>| async move {
                        let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                        r[2] |= 0x80;
                        Ok::<_, hyper::Error>(
                            hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                        )
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        (port, connector, conns)
    }

    fn upstream_to(dot: bool, port: u16, connector: TlsConnector) -> Arc<Upstream> {
        if dot {
            let mut d = Dot::new("127.0.0.1", port, &[]);
            d.connector = connector;
            Arc::new(Upstream::Dot(Arc::new(d)))
        } else {
            let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
            d.connector = connector;
            Arc::new(Upstream::Doh(Arc::new(d)))
        }
    }

    /// One handover can change the network's facts three times or more (lost, the new network,
    /// its IPv6 resolver a moment later): a dial given up each time records no failed dial, so
    /// the working network's lookups are not refused for 3 s.
    #[tokio::test]
    async fn a_dial_given_up_by_many_changes_refuses_nothing() {
        for dot in [false, true] {
            let works = Arc::new(AtomicBool::new(false));
            let (port, connector, _) = held_until_works(dot, works.clone()).await;
            let up = upstream_to(dot, port, connector);
            let u = up.clone();
            let first = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7401, "a.test", dns::TYPE_A)).await });
            for _ in 0..3 {
                tokio::time::sleep(Duration::from_millis(60)).await;
                up.reset_connections(true);
            }
            let _ = first.await.unwrap();
            works.store(true, Ordering::SeqCst);
            let r = up.exchange(&[], &dns::build_query(0x7402, "b.test", dns::TYPE_A)).await;
            assert!(r.is_ok(), "{}: refused on the working network: {:?}", up.describe(), r.err());
        }
    }

    /// The network is lost while a dial runs: the lookup fails at once (no dial is made without
    /// a network), it does not dial again and wait.
    #[tokio::test]
    async fn losing_the_network_during_a_dial_fails_the_lookup_at_once() {
        for dot in [false, true] {
            let (port, connector, conns) = held_until_works(dot, Arc::new(AtomicBool::new(false))).await;
            let up = upstream_to(dot, port, connector);
            let u = up.clone();
            let t0 = std::time::Instant::now();
            let q = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7501, "a.test", dns::TYPE_A)).await });
            tokio::time::sleep(Duration::from_millis(100)).await;
            up.reset_connections(false);
            assert!(q.await.unwrap().is_err(), "{}", up.describe());
            assert!(t0.elapsed() < Duration::from_millis(600), "{}: took {:?}", up.describe(), t0.elapsed());
            assert_eq!(conns.load(Ordering::SeqCst), 1, "{}: dialled again without a network", up.describe());
            assert_eq!(up.dial_failed_at(), 0, "{}", up.describe());
        }
    }

    /// A DoH or DoT server whose first connection answers its first query only and then goes
    /// silent (the network behind it is gone), and whose later connections answer every query; its
    /// port, the connector that trusts it and the connections it accepted.
    async fn silent_after_first(dot: bool) -> (u16, TlsConnector, Arc<std::sync::atomic::AtomicUsize>) {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", if dot { b"dot" } else { b"h2" }).await;
        let port = l.local_addr().unwrap().port();
        let conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let c = conns.clone();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let first = c.fetch_add(1, Ordering::SeqCst) == 0;
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    let mut answered = 0;
                    if dot {
                        while let Ok(len) = t.read_u16().await {
                            let mut m = vec![0u8; len as usize];
                            if t.read_exact(&mut m).await.is_err() {
                                return;
                            }
                            answered += 1;
                            if first && answered > 1 {
                                continue;
                            }
                            m[2] |= 0x80;
                            let mut out = len.to_be_bytes().to_vec();
                            out.extend_from_slice(&m);
                            let _ = t.write_all(&out).await;
                        }
                        return;
                    }
                    let count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                        let count = count.clone();
                        async move {
                            let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                            if first && count.fetch_add(1, Ordering::SeqCst) >= 1 {
                                tokio::time::sleep(Duration::from_secs(20)).await;
                            }
                            r[2] |= 0x80;
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder().header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        (port, connector, conns)
    }

    /// A query waiting on an open connection when the network changes is asked again on the new
    /// network at once (it waited its whole 5 s on the old network's connection).
    #[tokio::test]
    async fn a_network_change_moves_a_waiting_query_to_the_new_network() {
        for dot in [false, true] {
            // The first connection answers the first query only; then it goes silent (the old
            // network gone), and the next connection answers.
            let (port, connector, _) = silent_after_first(dot).await;
            let up = upstream_to(dot, port, connector);
            up.exchange(&[], &dns::build_query(0x7601, "a.test", dns::TYPE_A)).await.unwrap();
            let u = up.clone();
            let t0 = std::time::Instant::now();
            let q = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7602, "b.test", dns::TYPE_A)).await });
            tokio::time::sleep(Duration::from_millis(200)).await;
            up.reset_connections(true);
            assert!(q.await.unwrap().is_ok(), "{}", up.describe());
            assert!(t0.elapsed() < Duration::from_millis(1500), "{}: took {:?}", up.describe(), t0.elapsed());
        }
    }

    /// Closing an idle DoT connection does not hold the resolver while its polite close waits
    /// (a stuck writer held every new query up to a second).
    #[tokio::test]
    async fn closing_an_idle_dot_connection_does_not_hold_new_queries() {
        let (port, connector, _) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7701, "a.test", dns::TYPE_A)).await.unwrap();
        let (c, _) = d.conn.lock().clone().unwrap();
        // A write that does not finish holds the writer.
        let held = tokio::spawn(async move {
            let _w = c.writer.lock().await;
            tokio::time::sleep(Duration::from_secs(5)).await;
        });
        tokio::time::sleep(Duration::from_millis(50)).await;
        d.last_used.store(0, Ordering::Relaxed);
        let closer = d.clone();
        tokio::spawn(async move { closer.close_if_idle(1).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        let t0 = std::time::Instant::now();
        let _ = d.conn().await;
        assert!(t0.elapsed() < Duration::from_millis(500), "a new query waited {:?}", t0.elapsed());
        held.abort();
    }

    /// Aborting an idle DoT close while its polite TLS shutdown waits (e.g. screen-off stopping
    /// the idle watcher) still closes the connection and stops its reader task.
    #[tokio::test]
    async fn aborting_an_idle_dot_close_still_closes_the_connection() {
        let (port, connector, _) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7702, "a.test", dns::TYPE_A)).await.unwrap();
        let (c, _) = d.conn.lock().clone().unwrap();
        let c_hold = c.clone();
        let held = tokio::spawn(async move {
            let _w = c_hold.writer.lock().await;
            tokio::time::sleep(Duration::from_secs(5)).await;
        });
        tokio::time::sleep(Duration::from_millis(50)).await;
        d.last_used.store(0, Ordering::Relaxed);
        let closer = d.clone();
        let task = tokio::spawn(async move { closer.close_if_idle(1).await });
        for _ in 0..40 {
            if d.conn.lock().is_none() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(d.conn.lock().is_none(), "close_if_idle took the connection");
        task.abort();
        let _ = task.await;
        held.abort();
        assert!(c.dead.load(Ordering::Acquire), "connection must close when close_if_idle is aborted");
    }

    /// A network change closes the old network's connection at once even while another query
    /// holds the resolver (a dial on its way): it was left open, and a query waiting on it waited
    /// its whole 5 s.
    #[tokio::test]
    async fn a_network_change_closes_the_connection_while_a_dial_holds_the_resolver() {
        let (port, connector, _) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7801, "a.test", dns::TYPE_A)).await.unwrap();
        let (c, _) = d.conn.lock().clone().unwrap();
        let up = Upstream::Dot(d.clone());
        let held = d.dialing.lock().await;
        up.reset_connections(true);
        assert!(c.dead.load(Ordering::Acquire), "DoT: the old network's connection stayed open");
        drop(held);

        let (port, connector, _) = doh_server(Duration::ZERO).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7802, "a.test", dns::TYPE_A)).await.unwrap();
        let (_, _, s) = d.usable().unwrap();
        let up = Upstream::Doh(d.clone());
        let held = d.dialing.lock().await;
        up.reset_connections(true);
        assert!(d.conn.lock().is_none(), "DoH: the old network's connection stayed open");
        let t0 = std::time::Instant::now();
        while !s.is_closed() && t0.elapsed() < Duration::from_secs(2) {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert!(s.is_closed(), "DoH: the old network's connection is still open");
        drop(held);
    }

    /// A DoT query waiting on a connection when the network changes is asked again at once, even
    /// when that connection was not closed (it waited its whole 5 s: DoT did not watch the
    /// network).
    #[tokio::test]
    async fn a_dot_query_gives_up_on_a_network_change() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        // The first connection answers its first query only; later ones answer every query.
        tokio::spawn(async move {
            let mut n = 0;
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                n += 1;
                let (a, first) = (acceptor.clone(), n == 1);
                tokio::spawn(async move {
                    let Ok(mut t) = a.accept(s).await else { return };
                    let mut answered = 0;
                    while let Ok(len) = t.read_u16().await {
                        let mut m = vec![0u8; len as usize];
                        if t.read_exact(&mut m).await.is_err() {
                            return;
                        }
                        answered += 1;
                        if first && answered > 1 {
                            continue;
                        }
                        m[2] |= 0x80;
                        let mut out = len.to_be_bytes().to_vec();
                        out.extend_from_slice(&m);
                        let _ = t.write_all(&out).await;
                    }
                });
            }
        });
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7901, "a.test", dns::TYPE_A)).await.unwrap();
        let (c, _) = d.conn.lock().clone().unwrap();
        let q = {
            let d = d.clone();
            tokio::spawn(async move { d.exchange(&dns::build_query(0x7902, "b.test", dns::TYPE_A)).await })
        };
        let t0 = std::time::Instant::now();
        while c.pending.lock().is_empty() && t0.elapsed() < Duration::from_secs(5) {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert_eq!(c.pending.lock().len(), 1, "the second query never reached the connection");
        // The network changes; its connection is left as it is (a teardown that came late).
        d.network.send_modify(|n| n.n += 1);
        let r = tokio::time::timeout(Duration::from_millis(2500), q).await.expect("the query waited on the old network's connection");
        r.unwrap().expect("answered on the new network");
    }

    /// A lookup of a resolver's name that hangs (a dying network) holds neither a resolver
    /// written as an address (nothing to look up) nor another name's lookup.
    #[tokio::test]
    async fn a_hung_name_lookup_holds_neither_an_address_nor_a_second_lookup() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let a = acceptor.clone();
                tokio::spawn(async move {
                    if let Ok(mut t) = a.accept(s).await {
                        let _ = t.read_u8().await;
                    }
                });
            }
        });
        let hung = NAME_LOOKUPS.acquire().await.unwrap();
        let dialled =
            tokio::time::timeout(Duration::from_secs(2), tls_connect("127.0.0.1", port, &[], (true, true), &connector, &NameCache::default(), 0)).await;
        assert!(dialled.expect("an address waited behind the hung lookup").is_ok());
        let looked_up = tokio::time::timeout(Duration::from_secs(2), lookup_resolver("localhost", port)).await;
        assert!(!looked_up.expect("a second name waited behind the hung lookup").unwrap().is_empty());
        drop(hung);
    }

    /// A resolver given as a name (no bootstrap addresses) is looked up once per network: a
    /// reconnect on the same network dials the addresses kept from that lookup, while a network
    /// change, or a dial that reached none of them, has it looked up again. One dial tries at
    /// most 8 addresses.
    #[tokio::test]
    async fn a_reconnect_on_the_same_network_reuses_the_resolvers_addresses() {
        let (port, connector, conns) = dot_server_for("localhost", Duration::ZERO, false).await;
        let mut d = Dot::new("localhost", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        let up = Upstream::Dot(d.clone());
        d.exchange(&dns::build_query(0x7b01, "a.test", dns::TYPE_A)).await.unwrap();
        let first = d.names.get(current_net(&d.network)).expect("the looked-up addresses are kept");
        // The next query makes a new connection (as after a long idle).
        d.stale.store(true, Ordering::Release);
        d.exchange(&dns::build_query(0x7b02, "b.test", dns::TYPE_A)).await.unwrap();
        assert_eq!(conns.load(Ordering::SeqCst), 2, "no new connection was made");
        let kept = d.names.get(current_net(&d.network)).expect("kept after the reconnect");
        assert!(Arc::ptr_eq(&first, &kept), "looked up again on the same network");

        up.reset_connections(true);
        assert!(d.names.0.lock().is_none(), "kept across a network change");
        d.exchange(&dns::build_query(0x7b03, "c.test", dns::TYPE_A)).await.unwrap();
        let again = d.names.get(current_net(&d.network)).expect("looked up on the new network");
        assert!(!Arc::ptr_eq(&first, &again), "the old network's addresses were dialled");

        // Addresses that no longer answer are forgotten with the failed dial.
        let closed = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
        d.names.put(current_net(&d.network), Arc::from([closed]));
        d.stale.store(true, Ordering::Release);
        assert!(d.exchange(&dns::build_query(0x7b04, "d.test", dns::TYPE_A)).await.is_err());
        assert!(d.names.0.lock().is_none(), "kept after none of them answered");

        let many: Vec<SocketAddr> = (1..=12).map(|i| SocketAddr::from(([192, 0, 2, i], 853))).collect();
        assert_eq!(dial_addresses(&many, (true, true)), many[..8]);
    }

    /// An idle close that found the connection idle and waited for the resolver keeps it when
    /// a query came meanwhile (it closed the connection under that query).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_idle_close_keeps_a_connection_used_meanwhile() {
        let (port, connector, conns) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7a01, "a.test", dns::TYPE_A)).await.unwrap();
        let held = d.conn.lock();
        // Idle for longer than the 1 ms asked below (host test builds count the clock from the
        // process start, so a real 30 s cannot be set back).
        d.last_used.store(0, Ordering::Relaxed);
        let closing = {
            let d = d.clone();
            tokio::spawn(async move { d.close_if_idle(1).await })
        };
        // Lets the closer reach the lock (whether it did changes nothing in the outcome).
        std::thread::sleep(Duration::from_millis(50));
        // A query now (a moment ahead of the clock, so no tick makes it look idle again).
        d.last_used.store(now_ms() + 60_000, Ordering::Relaxed);
        drop(held);
        assert!(!closing.await.unwrap(), "DoT: closed after a query came");
        d.exchange(&dns::build_query(0x7a02, "b.test", dns::TYPE_A)).await.unwrap();
        assert_eq!(conns.load(Ordering::SeqCst), 1, "DoT: the connection was closed under the query");

        let (port, connector, conns) = doh_server(Duration::ZERO).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7a03, "a.test", dns::TYPE_A)).await.unwrap();
        let held = d.conn.lock();
        d.last_used.store(0, Ordering::Relaxed);
        let closing = {
            let d = d.clone();
            std::thread::spawn(move || d.close_if_idle(1))
        };
        std::thread::sleep(Duration::from_millis(50));
        // A query now (a moment ahead of the clock, so no tick makes it look idle again).
        d.last_used.store(now_ms() + 60_000, Ordering::Relaxed);
        drop(held);
        assert!(!closing.join().unwrap(), "DoH: closed after a query came");
        d.exchange(&dns::build_query(0x7a04, "b.test", dns::TYPE_A)).await.unwrap();
        assert_eq!(conns.load(Ordering::SeqCst), 1, "DoH: the connection was closed under the query");
    }

    /// A connection dialled while the idle watcher is closing the previous one (a DoT close waits
    /// up to a second for the server) is watched too: it is closed when idle, not left open until
    /// the screen goes off.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_connection_dialled_during_the_idle_close_is_watched() {
        let (port, connector, _) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        d.idle_close = Duration::from_millis(20);
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7b01, "a.test", dns::TYPE_A)).await.unwrap();
        // The server does not read the writer: the polite close waits (its second at most).
        let first = d.conn.lock().as_ref().unwrap().0.clone();
        let stuck = first.writer.lock().await;
        // The watcher has taken the connection out and waits for the writer.
        while d.conn.lock().is_some() {
            tokio::time::sleep(Duration::from_millis(1)).await;
        }
        d.conn().await.unwrap();
        drop(stuck);
        // The new connection has been idle since it was made: its watcher closes it.
        tokio::time::timeout(Duration::from_secs(10), async {
            while d.conn.lock().is_some() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("a connection dialled while the watcher closed the last one has no watcher");
    }

    /// A connection dialled right after the watcher closed the last one (its task may not have
    /// ended yet) is watched, whichever comes first.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_connection_dialled_as_the_watcher_ends_is_watched() {
        let (port, connector, _) = doh_server(Duration::ZERO).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        d.idle_close = Duration::from_millis(5);
        let d = Arc::new(d);
        for i in 0..30u16 {
            d.exchange(&dns::build_query(0x7c00 + i, "a.test", dns::TYPE_A)).await.unwrap();
            tokio::time::timeout(Duration::from_secs(10), async {
                while d.conn.lock().is_some() {
                    tokio::task::yield_now().await;
                }
            })
            .await
            .expect("an idle connection was not closed");
        }
    }

    /// A server's error status for one query leaves the connection, and the queries waiting on it,
    /// alone: the connection works.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_doh_error_status_does_not_drop_other_queries_on_the_connection() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let slow_seen = Arc::new(tokio::sync::Notify::new());
        let gate = Arc::new(tokio::sync::Semaphore::new(0));
        {
            let (slow_seen, gate) = (slow_seen.clone(), gate.clone());
            tokio::spawn(async move {
                loop {
                    let Ok((s, _)) = l.accept().await else { return };
                    let (a, slow_seen, gate) = (acceptor.clone(), slow_seen.clone(), gate.clone());
                    tokio::spawn(async move {
                        let Ok(t) = a.accept(s).await else { return };
                        let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                            let (slow_seen, gate) = (slow_seen.clone(), gate.clone());
                            async move {
                                let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                                let name = dns::parse_query(&r).unwrap().name;
                                if name.as_str() == "slow.test" {
                                    slow_seen.notify_one();
                                    gate.acquire().await.unwrap().forget();
                                }
                                let status = if name.as_str() == "bad.test" { 503 } else { 200 };
                                r[2] |= 0x80;
                                Ok::<_, hyper::Error>(
                                    hyper::Response::builder()
                                        .status(status)
                                        .header("content-type", "application/dns-message")
                                        .body(Full::new(Bytes::from(r)))
                                        .unwrap(),
                                )
                            }
                        });
                        let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                    });
                }
            });
        }
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        let slow = {
            let d = d.clone();
            tokio::spawn(async move { d.exchange(&dns::build_query(0x7d01, "slow.test", dns::TYPE_A)).await })
        };
        slow_seen.notified().await;
        let bad = d.exchange(&dns::build_query(0x7d02, "bad.test", dns::TYPE_A)).await;
        assert!(bad.unwrap_err().to_string().contains("doh status"));
        gate.add_permits(8);
        assert!(slow.await.unwrap().is_ok(), "the other query on the connection failed");
        // The failing query asked again on a connection of its own, not on the one that said no.
        assert_eq!(d.dials.load(Ordering::Relaxed), 2, "the retry of the failed query did not dial");
    }

    /// A DoH server whose first connection answers every query with `status` and whose later
    /// ones answer 200.
    async fn doh_server_failing_first(status: u16) -> (u16, TlsConnector) {
        doh_server_failing(status, 200).await
    }

    /// A DoH server whose first connection answers every query with `first` and whose later ones
    /// with `later`.
    async fn doh_server_failing(first_status: u16, later_status: u16) -> (u16, TlsConnector) {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let accepted = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let first = accepted.fetch_add(1, Ordering::SeqCst) == 0;
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| async move {
                        let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                        r[2] |= 0x80;
                        let code = if first { first_status } else { later_status };
                        Ok::<_, hyper::Error>(
                            hyper::Response::builder().status(code).header("content-type", "application/dns-message").body(Full::new(Bytes::from(r))).unwrap(),
                        )
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        (port, connector)
    }

    /// A connection whose server answers every query with a server error (or 421, which asks for
    /// another connection) is not asked again: the query goes to a new connection, and later
    /// queries do not find the bad one.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_doh_server_error_is_asked_again_on_a_new_connection() {
        for status in [503u16, 421] {
            let (port, connector) = doh_server_failing_first(status).await;
            let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
            d.connector = connector;
            let d = Arc::new(d);
            let r = d.exchange(&dns::build_query(0x7d11, "a.test", dns::TYPE_A)).await;
            assert!(r.is_ok(), "status {status}: the query failed instead of going to a new connection: {r:?}");
            assert_eq!(d.dials.load(Ordering::Relaxed), 2, "status {status}");
            // A later query uses the good connection.
            d.exchange(&dns::build_query(0x7d12, "b.test", dns::TYPE_A)).await.unwrap();
            assert_eq!(d.dials.load(Ordering::Relaxed), 2, "status {status}: a later query dialled again");
        }
    }

    /// Any other error status is the server's answer to the query: it is not asked again, and
    /// the connection stays.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_doh_client_error_status_is_not_asked_again() {
        let (port, connector) = doh_server_failing_first(404).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        let r = d.exchange(&dns::build_query(0x7d21, "a.test", dns::TYPE_A)).await;
        assert!(r.unwrap_err().to_string().contains("doh status 404"));
        assert_eq!(d.dials.load(Ordering::Relaxed), 1, "the query was asked again on a new connection");
        assert!(d.conn.lock().is_some(), "the connection was dropped for an error status");
    }

    /// A server that keeps answering with an error does not cost a new connection per lookup:
    /// the connection is given up on once (and the query asked again on a new one), then kept, so
    /// a server in trouble is not dialled twice for every lookup of the phone.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_steady_doh_server_error_does_not_dial_on_every_lookup() {
        let (port, connector) = doh_server_failing(503, 503).await;
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        for i in 0..6 {
            let r = d.exchange(&dns::build_query(0x7e00 + i, "a.test", dns::TYPE_A)).await;
            assert!(r.unwrap_err().to_string().contains("doh status 503"));
        }
        let dials = d.dials.load(Ordering::Relaxed);
        assert!(dials <= 2, "{dials} connections for 6 lookups");
    }

    /// Giving up on a connection for a server error is allowed once per [`RETIRE_GAP_MS`].
    #[test]
    fn retiring_connections_is_rate_limited() {
        let last = AtomicU64::new(0);
        assert!(retire_allowed(&last, 5));
        assert!(!retire_allowed(&last, 5 + RETIRE_GAP_MS - 1));
        assert!(retire_allowed(&last, 5 + RETIRE_GAP_MS));
        assert!(!retire_allowed(&last, 5 + RETIRE_GAP_MS + 1));
    }

    /// A reused connection that goes silent is not waited on for its whole timeout: a second
    /// connection is made once the query has waited a second, and whichever answers first wins.
    #[tokio::test]
    async fn a_silent_reused_connection_is_raced_with_a_new_one() {
        for dot in [false, true] {
            let (port, connector, conns) = silent_after_first(dot).await;
            let up = upstream_to(dot, port, connector);
            up.exchange(&[], &dns::build_query(0x7f01, "a.test", dns::TYPE_A)).await.unwrap();
            let t0 = std::time::Instant::now();
            let r = up.exchange(&[], &dns::build_query(0x7f02, "b.test", dns::TYPE_A)).await;
            let took = t0.elapsed();
            assert!(r.is_ok(), "{}: {:?}", up.describe(), r.err());
            assert!(took >= Duration::from_millis(900) && took < Duration::from_millis(3000), "{}: took {took:?}", up.describe());
            assert_eq!(conns.load(Ordering::SeqCst), 2, "{}", up.describe());
            // Later queries use the new connection.
            up.exchange(&[], &dns::build_query(0x7f03, "c.test", dns::TYPE_A)).await.unwrap();
            assert_eq!(conns.load(Ordering::SeqCst), 2, "{}: dialled again", up.describe());
        }
    }

    /// A connection that is fresh, or whose answer comes within the second, is not raced.
    #[tokio::test]
    async fn only_a_reused_connection_that_is_silent_is_raced() {
        for dot in [false, true] {
            let (port, connector, conns) =
                if dot { dot_server(Duration::from_millis(1300), false).await } else { doh_server(Duration::from_millis(1300)).await };
            let up = upstream_to(dot, port, connector);
            // The first query dials its own connection: a slow answer on it is waited for.
            up.exchange(&[], &dns::build_query(0x7f11, "a.test", dns::TYPE_A)).await.unwrap();
            assert_eq!(conns.load(Ordering::SeqCst), 1, "{}: a fresh connection was raced", up.describe());
        }
    }

    /// With the screen off, the connection goes as the last query on it ends (nothing is left to
    /// close it while the phone sleeps), whenever it was opened; with the screen on, it stays.
    #[tokio::test]
    async fn a_connection_opened_while_the_screen_is_off_is_closed_after_its_query() {
        for dot in [false, true] {
            let (port, connector, conns) = if dot { dot_server(Duration::ZERO, false).await } else { doh_server(Duration::ZERO).await };
            let up = upstream_to(dot, port, connector);
            up.set_screen_off(true);
            for i in 0..2u16 {
                up.exchange(&[], &dns::build_query(0x8001 + i, "a.test", dns::TYPE_A)).await.unwrap();
                assert!(!up.has_connection(), "{}: the connection stayed open after query {i}", up.describe());
            }
            assert_eq!(conns.load(Ordering::SeqCst), 2, "{}", up.describe());
            up.set_screen_off(false);
            for i in 0..3u16 {
                up.exchange(&[], &dns::build_query(0x8011 + i, "a.test", dns::TYPE_A)).await.unwrap();
            }
            assert!(up.has_connection(), "{}: closed with the screen on", up.describe());
            assert_eq!(conns.load(Ordering::SeqCst), 3, "{}: one connection for the three queries", up.describe());
        }
    }

    /// The idle watcher wakes when the connection's idle time is up, not a whole interval after
    /// its last look: a query soon after the watcher started kept the connection open up to twice
    /// the idle time.
    #[tokio::test]
    async fn the_idle_watcher_closes_at_the_idle_deadline() {
        let idle = Duration::from_millis(800);
        for dot in [false, true] {
            let (port, connector, _) = if dot { dot_server(Duration::ZERO, false).await } else { doh_server(Duration::ZERO).await };
            let up = if dot {
                let mut d = Dot::new("127.0.0.1", port, &[]);
                d.connector = connector;
                d.idle_close = idle;
                Arc::new(Upstream::Dot(Arc::new(d)))
            } else {
                let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
                d.connector = connector;
                d.idle_close = idle;
                Arc::new(Upstream::Doh(Arc::new(d)))
            };
            let t0 = std::time::Instant::now();
            up.exchange(&[], &dns::build_query(0x8021, "a.test", dns::TYPE_A)).await.unwrap();
            tokio::time::sleep(Duration::from_millis(100)).await;
            up.exchange(&[], &dns::build_query(0x8022, "b.test", dns::TYPE_A)).await.unwrap();
            while up.has_connection() && t0.elapsed() < Duration::from_secs(4) {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            let closed = t0.elapsed();
            assert!(closed < Duration::from_millis(1300), "{}: closed after {closed:?}, the last query was at about 130 ms", up.describe());
        }
    }

    /// With the screen off, a connection that goes as its query ends takes its idle timer with
    /// it: nothing is left to time while the phone sleeps.
    #[tokio::test]
    async fn a_connection_closed_after_its_query_leaves_no_timer() {
        for dot in [false, true] {
            let (port, connector, _) = if dot { dot_server(Duration::ZERO, false).await } else { doh_server(Duration::ZERO).await };
            let up = upstream_to(dot, port, connector);
            up.set_screen_off(true);
            up.exchange(&[], &dns::build_query(0x7a01, "a.test", dns::TYPE_A)).await.unwrap();
            tokio::task::yield_now().await;
            assert!(!up.has_connection(), "{}", up.describe());
            assert!(!up.idle_timer_running(), "{}: the idle timer of a closed connection runs on", up.describe());
        }
    }

    /// A DoT query dropped while its write waits (the race's other branch won, the network
    /// changed) closes the connection: half a message on the stream would garble every later
    /// one.
    #[tokio::test]
    async fn a_dot_write_cut_short_closes_the_connection() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"dot").await;
        let port = l.local_addr().unwrap().port();
        // A server that takes the connection and reads nothing.
        tokio::spawn(async move {
            let mut held = Vec::new();
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                if let Ok(t) = acceptor.accept(s).await {
                    held.push(t);
                }
            }
        });
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        let (c, _, _) = d.connect().await.unwrap();
        // Fill the way to the server until a write waits.
        let chunk = vec![0u8; 64 * 1024];
        let mut full = false;
        for _ in 0..2048 {
            if tokio::time::timeout(Duration::from_millis(200), async { c.writer.lock().await.write_all(&chunk).await }).await.is_err() {
                full = true;
                break;
            }
        }
        assert!(full, "the writes never waited");
        let q = dns::build_query(0x7b01, "a.test", dns::TYPE_A);
        assert!(tokio::time::timeout(Duration::from_millis(300), d.ask_on(&c, &q)).await.is_err(), "the write did not wait");
        assert!(c.dead.load(Ordering::Acquire), "a connection with a write cut short is still in use");
    }

    /// When a query raced onto a second connection fails there with the server's own answer (a
    /// 404), that is its answer: not asked a third time, and the second connection is the one
    /// judged (the silent first one was already given up).
    #[tokio::test]
    async fn a_raced_query_keeps_the_second_connections_answer() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let later = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let (lc, accepted) = (later.clone(), Arc::new(std::sync::atomic::AtomicUsize::new(0)));
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                let first = accepted.fetch_add(1, Ordering::SeqCst) == 0;
                let (a, lc) = (acceptor.clone(), lc.clone());
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                        let (count, lc) = (count.clone(), lc.clone());
                        async move {
                            let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                            r[2] |= 0x80;
                            let mut code = 200;
                            if first && count.fetch_add(1, Ordering::SeqCst) >= 1 {
                                tokio::time::sleep(Duration::from_secs(20)).await;
                            } else if !first {
                                lc.fetch_add(1, Ordering::SeqCst);
                                code = 404;
                            }
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder()
                                    .status(code)
                                    .header("content-type", "application/dns-message")
                                    .body(Full::new(Bytes::from(r)))
                                    .unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let up = upstream_to(false, port, connector);
        up.exchange(&[], &dns::build_query(0x7c01, "a.test", dns::TYPE_A)).await.unwrap();
        let r = up.exchange(&[], &dns::build_query(0x7c02, "b.test", dns::TYPE_A)).await;
        assert!(r.unwrap_err().to_string().contains("404"), "the second connection's answer was lost");
        assert_eq!(later.load(Ordering::SeqCst), 1, "the 404 was asked for again");
        assert_eq!(up.dials(), 2);
    }

    /// A query dropped while the screen is off (its caller gave up) still closes the connection
    /// as it leaves, as one that ends does.
    #[tokio::test]
    async fn a_dropped_query_closes_the_connection_with_the_screen_off() {
        for dot in [false, true] {
            let slow = Duration::from_millis(2000);
            let (port, connector, _) = if dot { dot_server(slow, false).await } else { doh_server(slow).await };
            let up = upstream_to(dot, port, connector);
            up.set_screen_off(true);
            let u = up.clone();
            let q = tokio::spawn(async move { u.exchange(&[], &dns::build_query(0x7d01, "a.test", dns::TYPE_A)).await });
            tokio::time::sleep(Duration::from_millis(400)).await;
            assert!(up.has_connection(), "{}", up.describe());
            q.abort();
            let _ = q.await;
            assert!(!up.has_connection(), "{}: kept after its query was dropped with the screen off", up.describe());
        }
    }

    /// A DoT query dropped while it waits for the writer (another query writes) wrote nothing:
    /// the connection stays in use.
    #[tokio::test]
    async fn a_dot_query_dropped_before_writing_keeps_the_connection() {
        let (port, connector, _) = dot_server(Duration::ZERO, false).await;
        let mut d = Dot::new("127.0.0.1", port, &[]);
        d.connector = connector;
        let d = Arc::new(d);
        let (c, _, _) = d.connect().await.unwrap();
        let held = c.writer.lock().await;
        let q = dns::build_query(0x7e01, "a.test", dns::TYPE_A);
        assert!(tokio::time::timeout(Duration::from_millis(200), d.ask_on(&c, &q)).await.is_err());
        drop(held);
        assert!(!c.dead.load(Ordering::Acquire), "a connection closed for a query that wrote nothing");
    }

    /// When the first connection answers with the server's own error while the raced second one
    /// stays silent, that error is the answer, and the silent second connection is not kept (it
    /// was judged by the first one's status, and kept).
    #[tokio::test]
    async fn a_raced_query_forgets_a_second_connection_that_failed() {
        let (l, acceptor, connector) = tls_pair("127.0.0.1:0", "127.0.0.1", b"h2").await;
        let port = l.local_addr().unwrap().port();
        let accepted = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = l.accept().await else { return };
                // Later connections take queries and never answer.
                let first = accepted.fetch_add(1, Ordering::SeqCst) == 0;
                let a = acceptor.clone();
                tokio::spawn(async move {
                    let Ok(t) = a.accept(s).await else { return };
                    let count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
                    let svc = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
                        let count = count.clone();
                        async move {
                            let mut r = req.into_body().collect().await?.to_bytes().to_vec();
                            r[2] |= 0x80;
                            let mut code = 200;
                            if !first {
                                tokio::time::sleep(Duration::from_secs(30)).await;
                            } else if count.fetch_add(1, Ordering::SeqCst) >= 1 {
                                tokio::time::sleep(Duration::from_millis(1300)).await;
                                code = 404;
                            }
                            Ok::<_, hyper::Error>(
                                hyper::Response::builder()
                                    .status(code)
                                    .header("content-type", "application/dns-message")
                                    .body(Full::new(Bytes::from(r)))
                                    .unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http2::Builder::new(TokioExecutor::new()).serve_connection(TokioIo::new(t), svc).await;
                });
            }
        });
        let mut d = Doh::new(&format!("https://127.0.0.1:{port}/dns-query"), &[]).unwrap();
        d.connector = connector;
        let d = Arc::new(d);
        d.exchange(&dns::build_query(0x7e11, "a.test", dns::TYPE_A)).await.unwrap();
        let r = d.exchange(&dns::build_query(0x7e12, "b.test", dns::TYPE_A)).await;
        assert!(r.unwrap_err().to_string().contains("404"), "the first connection's answer was lost");
        assert_eq!(d.dials.load(Ordering::Relaxed), 2, "raced once");
        assert!(d.conn.lock().is_none(), "the silent second connection was kept");
    }
}
