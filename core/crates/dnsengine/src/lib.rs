//! DNS engine for the split tunnel: reads DNS queries from the TUN device, answers blocked names
//! locally, serves the cache, and forwards the rest upstream.

pub mod cache;
pub mod clock;
pub mod cpu;
pub mod dns;
// The loop core is used by the Android descriptor loop and by the host tests only.
#[cfg_attr(not(unix), allow(dead_code))]
mod engine;
pub mod health;
pub mod packet;
mod resolve;
pub mod runner;
pub mod stats;
pub mod tls;
pub mod upstream;

use arc_swap::ArcSwap;
use lru::LruCache;
use matcher::Filters;
use parking_lot::Mutex;
use serde::Deserialize;
use std::collections::HashSet;
use std::net::SocketAddr;
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

pub use dns::BlockMode;
pub use engine::run;
pub use resolve::{Resolved, resolve, resolve_family, resolve_with};
pub use stats::{Action, LogEntry};
pub use upstream::UpstreamConfig;

/// Settings pushed from the app as JSON. Every field has a default so old/new app versions
/// and partial updates never fail to parse.
#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct Config {
    pub upstream: UpstreamConfig,
    pub block_mode: BlockMode,
    pub blocked_ttl: u32,
    /// In-memory query log size; 0 disables logging (and UID lookups).
    pub log_capacity: usize,
    /// Look up the app behind each query (costs one binder call per query).
    pub resolve_uids: bool,
    /// Block responses whose CNAME chain points at a blocked domain (CNAME cloaking).
    pub cname_check: bool,
    pub optimistic_cache: bool,
    /// AAAA lookups answered with no address, so apps connect over IPv4 (see [`Shared::ipv4_only`]).
    pub ipv4_only: bool,
    pub cache_size: usize,
    /// Filtering is off until this unix-ms time (pause without any timer). For display and the
    /// log markers; the decision uses [`Config::pause_until_boot`].
    pub paused_until_ms: u64,
    /// What is left of the pause when the app sent this config (ms; `i64::MAX` = until Resume).
    /// Absent: worked out from `paused_until_ms`.
    pub pause_left_ms: Option<u64>,
    /// The pause end on the boot clock (0 = not paused), set when the config is applied: a
    /// wall-clock change (NTP, by hand) neither shortens nor lengthens a pause.
    #[serde(skip)]
    pub pause_until_boot: u64,
    pub tz_offset_s: i64,
    pub stats_path: Option<String>,
}

impl Config {
    /// Whether this config holds a pause (running or run out), by either clock.
    pub fn paused(&self) -> bool {
        self.paused_until_ms != 0 || self.pause_until_boot != 0
    }

    /// Fills [`Config::pause_until_boot`] from what the app sent.
    fn with_pause_deadline(mut self) -> Config {
        let left = match self.pause_left_ms {
            Some(l) => l,
            None => match self.paused_until_ms {
                0 => 0,
                u64::MAX => u64::MAX,
                u => u.saturating_sub(now_ms()),
            },
        };
        self.pause_until_boot = match left {
            0 => 0,
            l if l >= i64::MAX as u64 => u64::MAX,
            l => clock::boot_ms().saturating_add(l),
        };
        self
    }
}

impl Default for Config {
    fn default() -> Self {
        Config {
            upstream: UpstreamConfig::System,
            block_mode: BlockMode::NullIp,
            blocked_ttl: 60,
            log_capacity: 2000,
            resolve_uids: true,
            cname_check: true,
            optimistic_cache: true,
            ipv4_only: false,
            cache_size: 4096,
            paused_until_ms: 0,
            pause_left_ms: None,
            pause_until_boot: 0,
            tz_offset_s: 0,
            stats_path: None,
        }
    }
}

pub type UidLookup = Box<dyn Fn(u8, SocketAddr, SocketAddr) -> i32 + Send + Sync>;

#[derive(Default)]
pub struct Counters {
    pub packets: AtomicU64,
    pub dns_queries: AtomicU64,
    pub dropped: AtomicU64,
    pub rst_sent: AtomicU64,
    pub coalesced: AtomicU64,
    pub upstream_errors: AtomicU64,
    /// Answers too big for the client, sent as "truncated".
    pub truncated: AtomicU64,
    /// Queries answered SERVFAIL at once because too many names were in flight.
    pub overload: AtomicU64,
    /// Queries in flight during a move to another network, asked again there.
    pub dns_requeried: AtomicU64,
    /// The network's own names answered by its resolvers while an encrypted one is chosen.
    pub network_names: AtomicU64,
}

/// Callers waiting on one in-flight lookup: each gets the answer, or the error as text.
type Waiters = Vec<tokio::sync::oneshot::Sender<Result<Vec<u8>, String>>>;

/// State shared between the engine thread, the HTTPS filter and JNI callers.
pub struct Shared {
    pub filters: ArcSwap<Filters>,
    pub config: ArcSwap<Config>,
    pub system_servers: ArcSwap<Vec<SocketAddr>>,
    pub upstream: ArcSwap<upstream::Upstream>,
    upstream_cfg: Mutex<UpstreamConfig>,
    pub cache: Mutex<cache::Cache>,
    pub stats: Mutex<stats::Stats>,
    pub log: Mutex<stats::LogRing>,
    pub uid_lookup: OnceLock<UidLookup>,
    pub counters: Counters,
    /// Boot-clock ms of the start (uptime counts the time the phone slept).
    started: u64,
    pub efficiency_cpus: Mutex<Vec<usize>>,
    /// Boot-clock ms of the last stats write.
    last_persist: Mutex<u64>,
    /// Problems worth seeing after a stall (see `health`).
    pub health: Mutex<health::Ring>,
    /// Names being refreshed in the background for the proxy path (dedup).
    pub refreshing: Mutex<HashSet<cache::Key>>,
    /// Address families the underlying network can reach (a v4-only Wi-Fi never needs AAAA).
    pub has_v4: AtomicBool,
    pub has_v6: AtomicBool,
    /// Bumped whenever the underlying network itself changes (Wi-Fi <-> mobile, another Wi-Fi);
    /// connections from an older generation are not reused.
    pub net_generation: AtomicU64,
    /// Bumped with `net_generation` and when the search domains change: which resolver owns a
    /// name may have changed, so an answer asked before is not kept ([`Shared::keep_answer`]).
    /// Apart from `net_generation`, which the rebinding guard and the proxy's connections
    /// follow: new domains on the same network change neither.
    pub answer_generation: AtomicU64,
    /// Carries `net_generation`: long-lived connections (proxy upstreams, tunnels) watch it and
    /// close as soon as the network they were made on is gone.
    pub net_watch: tokio::sync::watch::Sender<u64>,
    /// Bumped when the rules change or filtering is paused or resumed: decisions taken at
    /// CONNECT (a DNS-blocked host answered by the proxy) are taken again.
    pub rules_watch: tokio::sync::watch::Sender<u64>,
    /// Handle of the current underlying network (0 = unknown).
    network: AtomicU64,
    /// The stretch without a network being recorded, if any (see [`Shared::offline_failure`]).
    episode: Mutex<Option<Episode>>,
    /// Set while `episode` is Some: lets the hot paths skip the lock.
    in_episode: AtomicBool,
    /// What the app calls the current network ("Wi-Fi", "Mobile data"), for the recorder, and the
    /// one the last network-change event named.
    net_label: Mutex<String>,
    net_announced: Mutex<String>,
    /// The network's own search domains (DHCP): names under them are local by definition.
    pub search_domains: ArcSwap<Vec<String>>,
    /// Names whose upstream answer had a public address on the current network (the rebinding
    /// guard: a name that turns local shortly after on the same network is an attack, not split
    /// DNS). Stored in a two-window Bloom filter so wildcard subdomain floods cannot evict entries.
    public_seen: Mutex<PublicSeen>,
    /// The screen, as the app last reported it (unknown until it reports it coming on).
    screen: AtomicU8,
    /// In-flight lookups of the proxy path, keyed by name/type and answer generation so parallel
    /// connections on the same network generation share one upstream query without joining a
    /// pre-change lookup.
    pub(crate) lookups: Mutex<std::collections::HashMap<(cache::Key, u64), Waiters>>,
    /// The minute each (host, action, app, page) of the proxy was last logged (see
    /// [`Shared::record`]), by a keyed 64-bit hash of the four: a lookup copies no text.
    log_seen: Mutex<LruCache<u64, u64>>,
    /// The random key of those hashes.
    log_seen_key: std::collections::hash_map::RandomState,
    /// The current pause's "Resumed" marker is in the log (put there by the first record after
    /// a timed pause ran out, or by the config that ended it).
    resume_logged: AtomicBool,
    /// Held while the markers are decided ([`Shared::mark_pause`], [`Shared::resume_if_ran_out`]):
    /// a record that read a config before a newer one came in must not mark against the old one.
    marking: Mutex<()>,
    /// Serializes stats writes and holds the highest snapshot number written to disk, so a
    /// synchronous `persist_stats` waits for any write in flight even when nothing new is dirty.
    stats_writing: Arc<Mutex<u64>>,
    /// Highest stats snapshot number taken; ahead of `stats_writing` while an async write is queued.
    stats_seq: AtomicU64,
}

/// One stretch without a usable network, recorded as a single event.
struct Episode {
    /// Unix ms of its start: identifies its event in the recorder.
    t: u64,
    /// Boot-clock ms of its start.
    boot: u64,
    connects: u64,
    lookups: u64,
}

/// What the app has said about the screen ([`Shared::screen_on`], [`Shared::screen_off`]);
/// unknown until its first report.
const SCREEN_UNKNOWN: u8 = 0;
const SCREEN_ON: u8 = 1;
const SCREEN_OFF: u8 = 2;

const PERSIST_EVERY_SECS: u64 = 15 * 60;
/// How long a public answer for a name counts for the rebinding guard.
const PUBLIC_SEEN_MS: u64 = 10 * 60 * 1000;
const PUBLIC_SEEN_WORDS: usize = 4096;
const PUBLIC_SEEN_BITS: usize = PUBLIC_SEEN_WORDS * 64;
/// Names one window takes before it stops vouching: with 5 hashes over 262,144 bits, about one
/// name in a hundred that was never added would read as added at this point, and far more beyond.
const PUBLIC_SEEN_MAX_NAMES: u32 = 26_000;

/// Fixed-size two-window Bloom filter (64 KiB: 32 KiB a window) of hostnames that resolved to a
/// public address on the current network. Immune to LRU eviction by subdomain floods and cleared
/// on network change. A window that took [`PUBLIC_SEEN_MAX_NAMES`] names no longer answers (a flood
/// of wildcard names fills it): "not seen" is the safe answer, the caller's own check (the
/// answer's TTL, asked again) then decides, so a split-DNS name is never mistaken for a
/// rebinding one because the filter was full.
struct PublicSeen {
    net_gen: u64,
    bucket: u64,
    cur: Box<[u64; PUBLIC_SEEN_WORDS]>,
    prev: Box<[u64; PUBLIC_SEEN_WORDS]>,
    /// Names added to each window.
    cur_names: u32,
    prev_names: u32,
    h1: std::collections::hash_map::RandomState,
    h2: std::collections::hash_map::RandomState,
}

impl PublicSeen {
    fn new() -> Self {
        Self {
            net_gen: 0,
            bucket: 0,
            cur: vec![0u64; PUBLIC_SEEN_WORDS].into_boxed_slice().try_into().unwrap(),
            prev: vec![0u64; PUBLIC_SEEN_WORDS].into_boxed_slice().try_into().unwrap(),
            cur_names: 0,
            prev_names: 0,
            h1: std::collections::hash_map::RandomState::new(),
            h2: std::collections::hash_map::RandomState::new(),
        }
    }

    fn hashes(&self, name: &str) -> (usize, usize) {
        use std::hash::BuildHasher;
        (self.h1.hash_one(name) as usize, self.h2.hash_one(name) as usize | 1)
    }

    fn set(bits: &mut [u64; PUBLIC_SEEN_WORDS], h1: usize, h2: usize) {
        for i in 0..5usize {
            let idx = h1.wrapping_add(i.wrapping_mul(h2)) & (PUBLIC_SEEN_BITS - 1);
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }
    }

    fn has(bits: &[u64; PUBLIC_SEEN_WORDS], h1: usize, h2: usize) -> bool {
        (0..5usize).all(|i| {
            let idx = h1.wrapping_add(i.wrapping_mul(h2)) & (PUBLIC_SEEN_BITS - 1);
            (bits[idx >> 6] & (1u64 << (idx & 63))) != 0
        })
    }

    fn insert(&mut self, name: &str, net_gen: u64, now_ms: u64) {
        if net_gen < self.net_gen {
            return;
        }
        let bucket = now_ms / PUBLIC_SEEN_MS;
        if net_gen > self.net_gen {
            self.cur.fill(0);
            self.prev.fill(0);
            (self.cur_names, self.prev_names) = (0, 0);
            self.net_gen = net_gen;
            self.bucket = bucket;
        } else if bucket == self.bucket.saturating_add(1) {
            std::mem::swap(&mut self.cur, &mut self.prev);
            self.prev_names = self.cur_names;
            self.cur.fill(0);
            self.cur_names = 0;
            self.bucket = bucket;
        } else if bucket > self.bucket {
            self.cur.fill(0);
            self.prev.fill(0);
            (self.cur_names, self.prev_names) = (0, 0);
            self.bucket = bucket;
        }
        // A full window takes no more: it is not asked any more either.
        if self.cur_names >= PUBLIC_SEEN_MAX_NAMES {
            return;
        }
        let (h1, h2) = self.hashes(name);
        // A name noted again (every refresh of its answer does) is not a new name.
        if !Self::has(&self.cur, h1, h2) {
            self.cur_names += 1;
        }
        Self::set(&mut self.cur, h1, h2);
    }

    fn contains(&self, name: &str, net_gen: u64, now_ms: u64) -> bool {
        if self.net_gen != net_gen {
            return false;
        }
        let bucket = now_ms / PUBLIC_SEEN_MS;
        let (h1, h2) = self.hashes(name);
        // A window that took too many names is left out: it would vouch for names it never saw.
        let cur = self.cur_names < PUBLIC_SEEN_MAX_NAMES && Self::has(&self.cur, h1, h2);
        if bucket == self.bucket {
            cur || (self.prev_names < PUBLIC_SEEN_MAX_NAMES && Self::has(&self.prev, h1, h2))
        } else if bucket == self.bucket.saturating_add(1) {
            cur
        } else {
            false
        }
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

impl Shared {
    pub fn new(config: Config) -> Arc<Shared> {
        let config = config.with_pause_deadline();
        let mut stats = config.stats_path.as_deref().map(load_stats).unwrap_or_default();
        stats.roll_day(local_day(config.tz_offset_s));
        let upstream = upstream::Upstream::from_config(&config.upstream).unwrap_or(upstream::Upstream::System);
        Arc::new(Shared {
            filters: ArcSwap::from_pointee(Filters::empty()),
            system_servers: ArcSwap::from_pointee(Vec::new()),
            upstream: ArcSwap::from_pointee(upstream),
            upstream_cfg: Mutex::new(config.upstream.clone()),
            cache: Mutex::new(cache::Cache::new(config.cache_size)),
            stats: Mutex::new(stats),
            log: Mutex::new(stats::LogRing::new(config.log_capacity)),
            uid_lookup: OnceLock::new(),
            counters: Counters::default(),
            started: clock::boot_ms(),
            efficiency_cpus: Mutex::new(Vec::new()),
            last_persist: Mutex::new(clock::boot_ms()),
            health: Mutex::new(health::Ring::default()),
            refreshing: Mutex::new(HashSet::new()),
            has_v4: AtomicBool::new(true),
            has_v6: AtomicBool::new(true),
            net_generation: AtomicU64::new(0),
            answer_generation: AtomicU64::new(0),
            net_watch: tokio::sync::watch::Sender::new(0),
            rules_watch: tokio::sync::watch::Sender::new(0),
            network: AtomicU64::new(0),
            episode: Mutex::new(None),
            in_episode: AtomicBool::new(false),
            net_label: Mutex::new(String::new()),
            net_announced: Mutex::new(String::new()),
            search_domains: ArcSwap::from_pointee(Vec::new()),
            public_seen: Mutex::new(PublicSeen::new()),
            screen: AtomicU8::new(SCREEN_UNKNOWN),
            lookups: Mutex::new(std::collections::HashMap::new()),
            log_seen: Mutex::new(LruCache::new(NonZeroUsize::new(512).unwrap())),
            log_seen_key: std::collections::hash_map::RandomState::new(),
            resume_logged: AtomicBool::new(false),
            marking: Mutex::new(()),
            stats_writing: Arc::new(Mutex::new(0)),
            stats_seq: AtomicU64::new(0),
            config: ArcSwap::from_pointee(config),
        })
    }

    pub fn set_config(&self, config: Config) {
        let config = config.with_pause_deadline();
        {
            let mut cur = self.upstream_cfg.lock();
            if *cur != config.upstream {
                match upstream::Upstream::from_config(&config.upstream) {
                    Ok(u) => {
                        self.upstream.store(Arc::new(u));
                        // After the store: a network report on another thread meanwhile either
                        // wrote the families before this read or reaches the new resolver itself.
                        let up = self.upstream.load();
                        up.set_families(self.has_v4.load(Ordering::SeqCst), self.has_v6.load(Ordering::SeqCst));
                        // Read again after telling it: a screen change meanwhile may have reached
                        // the resolver before this one (it loaded the new one, or the old one).
                        loop {
                            let off = self.screen.load(Ordering::SeqCst) == SCREEN_OFF;
                            up.set_screen_off(off);
                            if (self.screen.load(Ordering::SeqCst) == SCREEN_OFF) == off {
                                break;
                            }
                        }
                        drop(up);
                        *cur = config.upstream.clone();
                        // Answers from the previous resolver may differ (e.g. ISP-level blocking),
                        // also one still on its way: it is not kept (`keep_answer`, which reads
                        // the generation under this lock).
                        let mut cache = self.cache.lock();
                        self.answer_generation.fetch_add(1, Ordering::AcqRel);
                        cache.clear();
                    }
                    Err(e) => log::warn!("invalid upstream config: {e}"),
                }
            }
        }
        self.cache.lock().resize(config.cache_size);
        self.log.lock().set_capacity(config.log_capacity);
        // Stored before the markers: the rule watchers it wakes read the new config, and a
        // record made meanwhile sees the pause it brings.
        let new = Arc::new(config);
        let old = self.config.swap(new.clone());
        self.mark_pause(&old, &new);
    }

    /// Puts pause and resume markers into the query log (a pause is then seen as a stretch there,
    /// not guessed from a gap). Whether a pause runs or ran out is read on the boot clock, as the
    /// pause itself is (a wall-clock change moves neither); the markers carry wall times.
    fn mark_pause(&self, old: &Config, new: &Config) {
        // The same pause sent again (a pause can come without its wall-clock end, once the wall
        // time moved past it while the boot clock leaves time: `paused`).
        if old.paused_until_ms == new.paused_until_ms && old.paused() == new.paused() {
            return;
        }
        self.rules_watch.send_modify(|g| *g += 1);
        let _marking = self.marking.lock();
        let (now, boot) = (now_ms(), clock::boot_ms());
        let running = |c: &Config| c.pause_until_boot > boot;
        // Unless a record already marked it (`resume_if_ran_out`).
        if old.paused() && !self.resume_logged.swap(true, Ordering::Relaxed) {
            if !running(old) {
                // A timed pause that already ran out ended at its own time (one sent already
                // over has no boot-clock end: its own wall time, as sent).
                let end = match old.pause_until_boot {
                    0 => old.paused_until_ms.min(now),
                    b => now.saturating_sub(boot - b),
                };
                self.log_marker(Action::Resumed, end);
            } else if !running(new) {
                self.log_marker(Action::Resumed, now);
            }
        }
        if new.paused() {
            self.resume_logged.store(false, Ordering::Relaxed);
        }
        if running(new) && (!old.paused() || !running(old)) {
            self.log_marker(Action::Paused, now);
        }
    }

    /// A timed pause that ran out is marked "Resumed" (at its end) before the first record after
    /// it, so the log does not show lookups made after the pause above its end.
    fn resume_if_ran_out(&self, cfg: &Config) {
        let end = cfg.pause_until_boot;
        if end == 0 || end == u64::MAX || self.resume_logged.load(Ordering::Relaxed) || clock::boot_ms() < end {
            return;
        }
        // Decided with the markers locked, on the config as it is now: `cfg` may have been
        // replaced since it was read (a new pause re-arms the marker, and a mark for the pause
        // that ended would then be taken for the new one's, which would never be marked).
        let _marking = self.marking.lock();
        let cfg = self.config.load();
        let end = cfg.pause_until_boot;
        let boot = clock::boot_ms();
        if end != 0 && end != u64::MAX && boot >= end && !self.resume_logged.swap(true, Ordering::Relaxed) {
            self.log_marker(Action::Resumed, now_ms().saturating_sub(boot - end));
        }
    }

    fn log_marker(&self, a: Action, t: u64) {
        self.log.lock().push(LogEntry { s: 0, t, n: "".into(), q: 0, u: -1, a, r: None, l: None, us: 0, o: false, p: None, x: None });
    }

    /// What the app knows about the next network it reports: a name for the recorder and the
    /// search domains it hands out (names under them are local, see the proxy's rebinding guard).
    /// Single-label domains are left out: they add nothing to the built-in local names and
    /// would cover a whole top-level domain. So are public suffixes (`co.uk`, `github.io`): a
    /// network handing one out would take a whole public zone off encrypted DNS and make every
    /// name under it count as local.
    ///
    /// Names under a search domain the network no longer hands out leave the cache: the old
    /// network answered them itself (a hotspot's answer for a name under its domain may be
    /// forged), and on the next network they are asked of the encrypted resolver again.
    pub fn set_network_info(&self, label: &str, domains: Vec<String>) {
        *self.net_label.lock() = label.to_string();
        let domains: Vec<String> =
            domains.into_iter().map(|d| d.trim().trim_matches('.').to_ascii_lowercase()).filter(|d| d.contains('.') && !public_suffix(d)).collect();
        let mut domains = domains;
        domains.sort();
        domains.dedup();
        let new = Arc::new(domains);
        let old = self.search_domains.swap(new.clone());
        if *old != *new {
            // Which resolver owns a name changed: an answer asked before is not kept (see
            // [`Shared::keep_answer`]). The new network's resolvers come a moment later
            // ([`Shared::set_network`]), and an old network's answer landing in between would
            // otherwise be cached for the new one.
            self.answer_generation.fetch_add(1, Ordering::AcqRel);
        }
        // Names under a domain that came or went change owner: asked again.
        let changed: Vec<&String> = old.iter().filter(|d| !new.contains(d)).chain(new.iter().filter(|d| !old.contains(d))).collect();
        if !changed.is_empty() {
            self.cache.lock().evict_names(|n| changed.iter().any(|d| under_domain(n, d)));
        }
    }

    /// A stable key for the current network: its kind ("Wi-Fi", "Mobile data"), its search
    /// domains and its set of resolvers. What is learned about one network is kept apart from
    /// the others, also across restarts (so not the per-boot network handle).
    pub fn network_key(&self) -> u64 {
        let mut servers: Vec<std::net::IpAddr> = self.system_servers.load().iter().map(|s| s.ip()).collect();
        servers.sort();
        let mut d = ring::digest::Context::new(&ring::digest::SHA256);
        d.update(self.net_label.lock().as_bytes());
        for domain in self.search_domains.load().iter() {
            d.update(b"|");
            d.update(domain.as_bytes());
        }
        for s in servers {
            d.update(b"|");
            d.update(s.to_string().as_bytes());
        }
        u64::from_le_bytes(d.finish().as_ref()[..8].try_into().unwrap())
    }

    /// True if `host` is one of the network's search domains or under one.
    pub fn in_search_domain(&self, host: &str) -> bool {
        self.search_domains.load().iter().any(|d| under_domain(host, d))
    }

    /// Keeps an upstream answer: in the cache, and its public addresses for the rebinding guard.
    /// Not when the network changed while it was asked ([`Shared::net_generation`] was `asked_on`
    /// then): it reaches the app that asked, but an answer the old network gave for one of its
    /// own names, or a public one for a name the new network calls its own, must not be served
    /// on the new network.
    pub(crate) fn keep_answer(&self, asked_on: u64, key: &cache::Key, resp: &[u8], info: &dns::ResponseInfo) {
        // Both generations are read with the cache locked: `set_network` bumps them under the same
        // lock, so an answer that passes `asked_on` always pairs with the `net_generation` it was
        // answered on, never with a newer network that arrived right after the cache unlocked.
        let net_gen = {
            let mut cache = self.cache.lock();
            if self.answer_generation.load(Ordering::Acquire) != asked_on {
                return;
            }
            cache.insert(key.clone(), resp, info);
            self.net_generation.load(Ordering::Acquire)
        };
        self.note_answer_on(&key.name, info, net_gen);
    }

    /// Notes that `name` got an answer with a public address on `net_gen`.
    pub(crate) fn note_answer_on(&self, name: &str, info: &dns::ResponseInfo, net_gen: u64) {
        if info.addrs.iter().any(|ip| !cache::is_local(ip) && !ip.is_unspecified() && !ip.is_multicast()) {
            self.public_seen.lock().insert(name, net_gen, clock::boot_ms());
        }
    }

    /// Notes that `name` got an answer with a public address on the current network.
    #[cfg(test)]
    pub(crate) fn note_answer(&self, name: &str, info: &dns::ResponseInfo) {
        let g = self.net_generation.load(Ordering::Acquire);
        self.note_answer_on(name, info, g);
    }

    /// True if `name` resolved to a public address on this network within the last 10 minutes.
    pub fn saw_public_recently(&self, name: &str) -> bool {
        let g = self.net_generation.load(Ordering::Acquire);
        self.public_seen.lock().contains(name, g, clock::boot_ms())
    }

    /// The underlying network (`handle`, 0 if none) or its resolvers or address families changed.
    /// Returns true if anything changed.
    pub fn set_network(&self, servers: Vec<SocketAddr>, has_v4: bool, has_v6: bool, handle: u64) -> bool {
        // The resolver set, in any order: a reordering, or an address family showing up a few
        // seconds after the network, must not expire the whole cache and log a change.
        let set = |v: &[SocketAddr]| {
            let mut s = v.to_vec();
            s.sort();
            s.dedup();
            s
        };
        let servers_changed = set(&self.system_servers.load()) != set(&servers);
        // An unknown network (no addresses reported yet) must not stop either family; compared as
        // stored, so a repeated unknown report is no change.
        let (v4, v6) = if has_v4 || has_v6 { (has_v4, has_v6) } else { (true, true) };
        let families_changed = self.has_v4.load(Ordering::SeqCst) != v4 || self.has_v6.load(Ordering::SeqCst) != v6;
        self.system_servers.store(Arc::new(servers));
        self.has_v4.store(v4, Ordering::SeqCst);
        self.has_v6.store(v6, Ordering::SeqCst);
        self.upstream.load().set_families(v4, v6);
        // Upstream DNS sockets go out on this network.
        upstream::BIND_HANDLE.store(handle, Ordering::Relaxed);
        // Only a different network makes existing connections useless; a resolver or address
        // update on the same network (DHCP renewal, an IPv6 prefix) leaves them alone.
        let new_net = self.network.swap(handle, Ordering::AcqRel) != handle;
        let changed = servers_changed || families_changed;
        let mut bumped_net_gen = None;
        if new_net || servers_changed {
            // Bump `net_generation` and `answer_generation` under the cache lock so `keep_answer`
            // never pairs an accepted pre-change answer with the post-change `net_generation`.
            let mut c = self.cache.lock();
            if new_net {
                let g = self.net_generation.fetch_add(1, Ordering::AcqRel) + 1;
                self.answer_generation.fetch_add(1, Ordering::AcqRel);
                bumped_net_gen = Some(g);
            } else {
                // A resolver list change on the same network also invalidates in-flight answers
                // from the replaced resolver without disturbing `net_generation` or open proxy
                // connections.
                self.answer_generation.fetch_add(1, Ordering::AcqRel);
            }
            // A different network counts even when its resolver has the old one's address (two
            // home routers both at 192.168.1.1).
            if servers_changed || (new_net && handle != 0) {
                // New network: answers that only hold on the old one (private addresses, split DNS,
                // captive portals, negative answers) go; public ones are kept but refreshed on use.
                // An encrypted resolver's public answers do not depend on the network, but the
                // network's own names it did not answer do, and so does a public answer it gave for
                // a name the new network calls its own (a campus name answered at home must not be
                // served from the cache on campus without asking the network).
                c.evict_local();
                if matches!(**self.upstream.load(), upstream::Upstream::System) {
                    c.mark_stale();
                } else {
                    c.evict_names(|n| self.network_owns(n));
                }
            }
        }
        if let Some(g) = bumped_net_gen {
            self.net_watch.send_replace(g);
        }
        // Encrypted resolver connections were bound to the old network: not to its list of
        // resolvers, which a renewal or another address family changes on the same network.
        if new_net {
            self.upstream.load().reset_connections(handle != 0);
        }
        if self.offline() {
            // Lost: one event for the whole stretch, whatever fails meanwhile.
            if handle == 0 && (changed || new_net) {
                self.begin_episode();
            }
        } else {
            self.end_episode();
            if servers_changed || new_net {
                // Their kind only: the recorder goes into exported reports, and a network's public
                // resolver addresses name its provider.
                let desc = server_kinds(&self.system_servers.load()).join(",");
                let label = self.net_label.lock().clone();
                let from = std::mem::replace(&mut *self.net_announced.lock(), label.clone());
                let name = if label.is_empty() { "network".to_string() } else { label };
                let what = if from.is_empty() || from == name { name } else { format!("{from} → {name}") };
                self.event(health::Kind::NetworkChanged, "", 0, &format!("{what}, dns={desc} v4={v4} v6={v6}"));
            }
        }
        changed
    }

    /// Asks the upstream resolver `q`. With the network's own resolvers, a query in flight when
    /// the phone moves to another network is asked again there at once: the old network's
    /// resolver will not answer any more, and the query would wait its whole 3.5 s budget.
    /// Asked again once at most; encrypted resolvers reconnect by themselves.
    ///
    /// With an encrypted resolver, the names the network calls its own (see
    /// [`Shared::network_owns`]) still go to the network's resolvers first (the encrypted
    /// resolver gives a campus name its public address, unreachable from inside); the
    /// encrypted resolver answers them when the network's resolvers fail, and when the network
    /// answers one of its search-domain names with a public address: that could be its forgery
    /// of a public name, so the encrypted resolver's answer wins unless it has none. Local
    /// addresses, no addresses and private reverse names stay the network's.
    ///
    /// `waited`, asked once the answer came: whether anyone waited for it (not a background
    /// refresh, nor a lookup its caller gave up on).
    pub async fn upstream_exchange(&self, q: &[u8], waited: impl Fn() -> bool) -> std::io::Result<Vec<u8>> {
        // An answer someone waited for that came after more than a second is recorded: the
        // resolver's p99 is tens of ms, so such a wait is worth a trace. Slow refreshes nobody
        // waited for would only push real events out of the recorder.
        let t0 = std::time::Instant::now();
        let r = self.upstream_exchange_inner(q).await;
        let ms = t0.elapsed().as_millis();
        if r.is_ok()
            && ms > 1000
            && waited()
            && let Some(p) = dns::parse_query(q)
        {
            self.event(health::Kind::DnsSlow, &p.name, ms.min(u32::MAX as u128) as u32, "answer came late");
        }
        r
    }

    async fn upstream_exchange_inner(&self, q: &[u8]) -> std::io::Result<Vec<u8>> {
        let up = self.upstream.load_full();
        if matches!(*up, upstream::Upstream::System) {
            return self.system_exchange(q, None).await;
        }
        // No network at all: a dial could only time out (5 s per lookup, and a failed dial
        // recorded against the resolver).
        if self.network.load(Ordering::Relaxed) == 0 {
            return Err(std::io::Error::new(std::io::ErrorKind::NetworkDown, "no network"));
        }
        if !self.system_servers.load().is_empty()
            && let Some(p) = dns::parse_query(q)
            && self.network_owns(&p.name)
        {
            match self.system_exchange(q, Some(&p.name)).await {
                Ok(r) if !matches!(dns::rcode_of(&r), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED) => {
                    if !private_reverse_zone(&p.name) && holds_public_address(&r) {
                        // Waited for briefly: a network that blocks encrypted DNS must not hold
                        // its own names for the encrypted resolver's whole connect timeout. The
                        // query runs on as its own task, so a dial it started ends as it would
                        // (a failure is remembered, a connection kept), not cut off.
                        let (up, servers, q) = (up.clone(), self.system_servers.load_full(), q.to_vec());
                        let check = tokio::spawn(async move { up.exchange(&servers, &q).await });
                        match tokio::time::timeout(NETWORK_NAME_CHECK, check).await {
                            Ok(Ok(Ok(e))) if has_answers(&e) => return Ok(e),
                            Ok(Err(e)) => log::debug!("encrypted check for a network name ended: {e}"),
                            Ok(Ok(e)) => log::debug!(
                                "encrypted resolver has no answer for a network name ({}): the network's",
                                e.err().map_or("none".into(), |e| e.to_string())
                            ),
                            Err(_) => log::debug!("encrypted resolver slow for a network name: the network's answer"),
                        }
                    }
                    self.counters.network_names.fetch_add(1, Ordering::Relaxed);
                    return Ok(r);
                }
                r => log::debug!(
                    "network resolver failed for a local name ({}): asking the encrypted one",
                    r.err().map_or("server failure".into(), |e| e.to_string())
                ),
            }
        }
        up.exchange(&self.system_servers.load_full(), q).await
    }

    /// `q` to the network's own resolvers, asked again on the new network if the phone moves
    /// meanwhile. `owned`: the name, when an encrypted resolver is chosen and the query goes to
    /// the network's resolvers only because the network owns that name: on a network that does
    /// not own it, it is not asked in plaintext there (an error: the encrypted resolver is next).
    async fn system_exchange(&self, q: &[u8], owned: Option<&str>) -> std::io::Result<Vec<u8>> {
        let mut moved = self.net_watch.subscribe();
        let servers = self.system_servers.load_full();
        tokio::select! {
            r = upstream::system_exchange(&servers, q) => r,
            Ok(()) = moved.changed() => {
                if owned.is_some_and(|name| !self.network_owns(name)) {
                    return Err(std::io::Error::other("the name is not the new network's"));
                }
                self.counters.dns_requeried.fetch_add(1, Ordering::Relaxed);
                upstream::system_exchange(&self.system_servers.load_full(), q).await
            }
        }
    }

    /// Names only the network's own resolvers know: under its search domains, and the reverse
    /// zones of private address ranges.
    pub fn network_owns(&self, name: &str) -> bool {
        self.in_search_domain(name) || private_reverse_zone(name)
    }

    pub fn event(&self, k: health::Kind, host: &str, ms: u32, detail: &str) {
        // The kind only: release builds keep warnings, and the host and detail name visited sites
        // and pages, which logcat must not hold (the recorder keeps them for Diagnostics).
        log::warn!("{k:?} {ms}ms");
        self.health.lock().push(k, host, ms, detail);
    }

    /// No usable underlying network: none at all (lost, or not reported yet), or, with the
    /// network's own resolvers as upstream, one that names no resolver.
    pub fn offline(&self) -> bool {
        self.network.load(Ordering::Relaxed) == 0 || (self.system_servers.load().is_empty() && matches!(**self.upstream.load(), upstream::Upstream::System))
    }

    /// Starts recording a stretch without a network (once).
    fn begin_episode(&self) {
        let mut e = self.episode.lock();
        if e.is_none() {
            log::warn!("no network: failures are counted until it is back");
            let t = self.health.lock().push(health::Kind::NetworkLost, "", 0, "no network");
            *e = Some(Episode { t, boot: clock::boot_ms(), connects: 0, lookups: 0 });
            self.in_episode.store(true, Ordering::Release);
        }
    }

    /// Ends the stretch without a network: its event gets the length and what failed in it.
    fn end_episode(&self) {
        if !self.in_episode.load(Ordering::Acquire) {
            return;
        }
        // The flag goes down under the lock that holds the episode, as it goes up in
        // `begin_episode`: a new episode begun in between would be left open with the flag down.
        let ep = {
            let mut e = self.episode.lock();
            let Some(ep) = e.take() else { return };
            self.in_episode.store(false, Ordering::Release);
            ep
        };
        let ms = clock::since_ms(ep.boot).min(u32::MAX as u64) as u32;
        let n = |v: u64, what: &str| format!("{v} {what}{}", if v == 1 { "" } else { "s" });
        let detail = format!("no network: {} and {} failed", n(ep.connects, "connection"), n(ep.lookups, "DNS lookup"));
        self.health.lock().update(health::Kind::NetworkLost, ep.t, ms, &detail);
    }

    /// A connection or lookup that failed because there is no network (none at all, or the
    /// system says it is unreachable). Without a network every attempt fails the same way, often
    /// thousands of times, and each would flush the recorder: they are counted, and the stretch
    /// is recorded once.
    pub fn offline_failure(&self, k: health::Kind) {
        self.begin_episode();
        self.health.lock().count(k);
        if let Some(e) = self.episode.lock().as_mut() {
            if matches!(k, health::Kind::DnsFailed | health::Kind::DnsStaleServed) {
                e.lookups += 1;
            } else {
                e.connects += 1;
            }
        }
    }

    /// A connection just worked: a stretch without a network that began with an unreachable
    /// network (before the system reported it gone) is over.
    pub fn network_ok(&self) {
        if self.in_episode.load(Ordering::Relaxed) && !self.offline() {
            self.end_episode();
        }
    }

    /// A DNS failure for a query someone waits for (see [`Shared::offline_failure`]).
    pub fn dns_failure(&self, k: health::Kind, host: &str, ms: u32, detail: &str) {
        if self.offline() {
            self.offline_failure(k);
            return;
        }
        self.event(k, host, ms, detail);
    }

    /// Blocked count for today, for the widget (no JSON).
    pub fn blocked_today(&self) -> u64 {
        let cfg = self.config.load();
        let mut s = self.stats.lock();
        s.roll_day(local_day(cfg.tz_offset_s));
        s.blocked
    }

    pub fn set_filters(&self, filters: Filters) {
        self.filters.store(Arc::new(filters));
        // Cached answers were produced under the old rules only for allowed names, so they stay
        // valid for names still allowed; newly blocked names are checked before the cache anyway.
        self.rules_watch.send_modify(|g| *g += 1);
    }

    /// What the app calls the current network ("Wi-Fi", "Mobile data").
    pub fn network_label(&self) -> String {
        self.net_label.lock().clone()
    }

    /// Not paused, or the pause ran out (boot clock: sleep counts, wall-clock changes do not).
    pub fn filtering_active(&self, cfg: &Config) -> bool {
        cfg.pause_until_boot == 0 || clock::boot_ms() >= cfg.pause_until_boot
    }

    /// AAAA lookups get no address now: the switch is on and the network reaches IPv4 (directly
    /// or through NAT64), so leaving IPv6 out never leaves an app without an address. A pause
    /// does not turn it off: it works around the network, it is not a filter.
    pub fn ipv4_only(&self, cfg: &Config) -> bool {
        cfg.ipv4_only && self.has_v4.load(Ordering::Relaxed)
    }

    pub fn lookup_uid(&self, proto: u8, src: SocketAddr, dst: SocketAddr) -> i32 {
        match self.uid_lookup.get() {
            Some(f) => f(proto, src, dst),
            None => -1,
        }
    }

    /// Records one answered query in stats and the log, and persists stats when due.
    #[allow(clippy::too_many_arguments)]
    pub fn record(&self, name: &str, qtype: u16, uid: i32, action: Action, rule: Option<(String, String)>, latency_us: u32) {
        self.record_with(name, qtype, uid, action, rule, latency_us, None, None, false);
    }

    /// [`Shared::record`] of an answer that waited for an upstream exchange (see
    /// [`stats::Stats::add_from`]).
    pub(crate) fn record_waited(&self, name: &str, qtype: u16, uid: i32, action: Action, rule: Option<(String, String)>, latency_us: u32) {
        self.record_with(name, qtype, uid, action, rule, latency_us, None, None, true);
    }

    /// A request blocked inside a browser's page: to `host`, from a page of `page`, at `path`.
    pub fn record_request(&self, host: &str, uid: i32, rule: (String, String), page: &str, path: &str) {
        self.record_with(host, 0, uid, Action::Filtered, Some(rule), 0, Some(page), Some(path), false);
    }

    #[allow(clippy::too_many_arguments)]
    fn record_with(
        &self,
        name: &str,
        qtype: u16,
        uid: i32,
        action: Action,
        rule: Option<(String, String)>,
        latency_us: u32,
        page: Option<&str>,
        path: Option<&str>,
        waited: bool,
    ) {
        let cfg = self.config.load();
        self.resume_if_ran_out(&cfg);
        // The proxy's records (browsers' connections and in-page blocks) carry no DNS type.
        let proxy_record = qtype == 0;
        let persist = {
            let mut s = self.stats.lock();
            s.roll_day(local_day(cfg.tz_offset_s));
            s.add_from(name, uid, action, (!proxy_record).then_some(latency_us), waited);
            self.persist_due()
        };
        // The proxy's records are logged once per host, kind, app, page and minute (otherwise one browser alone
        // pushes every other app's lines out of the log within minutes); the counts above stay
        // exact.
        if proxy_record {
            let minute = now_ms() / 60_000;
            // Told apart: host, action, app and page (a second page's block of the same host gets
            // its own row, the one the user allows it from). Two of them with the same hash are
            // taken for one, and the second's line is not logged that minute; with a random key
            // that is a 1 in 2^64 chance no page can aim for, and its count stays exact.
            let k = std::hash::BuildHasher::hash_one(&self.log_seen_key, (name, action as u8, uid, page));
            let mut seen = self.log_seen.lock();
            if seen.get(&k) == Some(&minute) {
                drop(seen);
                if persist {
                    self.persist_stats_soon();
                }
                return;
            }
            seen.put(k, minute);
        }
        {
            let mut log = self.log.lock();
            if log.enabled() {
                let (r, l) = match rule {
                    Some((r, l)) => (Some(r.into_boxed_str()), Some(l.into_boxed_str())),
                    None => (None, None),
                };
                // Failures while there is no network: the log shows them as one stretch.
                let o = action == Action::Failed && self.offline();
                log.push(LogEntry {
                    s: 0,
                    t: now_ms(),
                    n: name.into(),
                    q: qtype,
                    u: uid,
                    a: action,
                    r,
                    l,
                    us: latency_us,
                    o,
                    p: page.map(Into::into),
                    x: path.map(Into::into),
                });
            }
        }
        if persist {
            self.persist_stats_soon();
        }
    }

    /// Writes stats without holding up the caller: inside a runtime (the proxy's workers, the
    /// DNS thread) the file write goes to its blocking pool.
    fn persist_stats_soon(&self) {
        let Some((path, bytes, seq)) = self.stats_snapshot(false) else { return };
        let writing = self.stats_writing.clone();
        match tokio::runtime::Handle::try_current() {
            Ok(h) => {
                h.spawn_blocking(move || write_atomic(&writing, &path, &bytes, seq));
            }
            Err(_) => write_atomic(&writing, &path, &bytes, seq),
        }
    }

    fn persist_due(&self) -> bool {
        let mut last = self.last_persist.lock();
        let now = clock::boot_ms();
        if now.saturating_sub(*last) < PERSIST_EVERY_SECS * 1000 {
            return false;
        }
        *last = now;
        true
    }

    /// Writes stats atomically (temp file + rename), waiting for any write already in flight even
    /// when nothing new is dirty.
    pub fn persist_stats(&self) {
        let mut last = self.stats_writing.lock();
        // If an asynchronous snapshot cleared `dirty` before reaching disk, write current stats now
        // so `onDestroy` never returns with those counts only in memory.
        let pending = *last < self.stats_seq.load(Ordering::Acquire);
        if let Some((path, bytes, seq)) = self.stats_snapshot(pending) {
            write_atomic_locked(&mut last, &path, &bytes, seq);
        }
    }

    /// The screen went off (an event, no timer; the app also reports it when the engine starts
    /// with the screen off): unsaved stats are written, and until the screen comes on again
    /// ([`Shared::screen_on`]) an encrypted resolver connection is closed as soon as no query is
    /// on it, now and after each query (nothing else would close it before the phone sleeps: the
    /// idle timer stops with it, and the server closing it later would wake the phone).
    pub fn screen_off(&self) {
        self.persist_stats();
        // The state first: a resolver chosen meanwhile reads it (`set_config`), or is the one
        // loaded here.
        self.screen.store(SCREEN_OFF, Ordering::SeqCst);
        self.upstream.load().set_screen_off(true);
    }

    /// The screen came on: connections are kept again.
    pub fn screen_on(&self) {
        self.screen.store(SCREEN_ON, Ordering::SeqCst);
        self.upstream.load().set_screen_off(false);
    }

    /// Memory pressure: freed memory goes back to the system, nothing else. Android calls this
    /// while the user browses too, so the screen-off work (a stats write, closing encrypted
    /// connections) stays on screen-off.
    pub fn trim_memory(&self) {
        release_free_memory();
    }

    /// The stats file's path and contents, if there is anything new to write (or `force`), with
    /// the snapshot's number (see [`write_atomic`]).
    fn stats_snapshot(&self, force: bool) -> Option<(String, Vec<u8>, u64)> {
        let cfg = self.config.load();
        let path = cfg.stats_path.clone()?;
        let mut s = self.stats.lock();
        if !s.dirty && !force {
            return None;
        }
        s.dirty = false;
        let seq = self.stats_seq.fetch_add(1, Ordering::AcqRel) + 1;
        serde_json::to_vec(&*s).ok().map(|b| (path, b, seq))
    }

    pub fn stats_json(&self) -> String {
        let cfg = self.config.load();
        let mut s = self.stats.lock();
        s.roll_day(local_day(cfg.tz_offset_s));
        s.report().to_string()
    }

    pub fn log_json(&self, since: u64, max: usize) -> String {
        let log = self.log.lock();
        serde_json::to_string(&log.since(since, max)).unwrap_or_else(|_| "[]".into())
    }

    /// The oldest `max` entries after `since` (forward paging).
    pub fn log_after_json(&self, since: u64, max: usize) -> String {
        let log = self.log.lock();
        serde_json::to_string(&log.after(since, max)).unwrap_or_else(|_| "[]".into())
    }

    /// Recorded problems, newest first.
    pub fn health_json(&self, max: usize) -> serde_json::Value {
        let h = self.health.lock();
        serde_json::json!({"counts": h.counts_json(), "events": h.recent(max)})
    }

    /// [`Shared::health_json`] for an exported report: scrubs the current custom encrypted DNS
    /// hostname from event details as defense-in-depth alongside upstream error redaction.
    pub fn report_health_json(&self, max: usize) -> serde_json::Value {
        let mut v = self.health_json(max);
        let described = self.upstream.load().describe();
        if let Some((_, host)) = described.split_once(' ')
            && let Some(events) = v["events"].as_array_mut()
        {
            for ev in events {
                if let Some(detail) = ev.get("detail").and_then(|d| d.as_str()) {
                    let clean = scrub_host(detail, host);
                    if clean != detail {
                        ev["detail"] = serde_json::Value::String(clean);
                    }
                }
            }
        }
        v
    }

    pub fn clear_log(&self) {
        self.log.lock().clear();
    }

    pub fn reset_stats(&self) {
        let cfg = self.config.load();
        {
            let mut s = self.stats.lock();
            *s = stats::Stats::default();
            s.roll_day(local_day(cfg.tz_offset_s));
            s.dirty = true;
        }
        self.persist_stats();
    }

    /// [`Shared::diagnostics_json`] for an exported report, which people post or send: the
    /// network's search domains (a school's or company's own domain) only counted, its resolvers
    /// only by kind (public ones name the provider), and an encrypted DNS server the user typed
    /// only by its provider's domain (see [`report_server`]).
    pub fn report_json(&self) -> serde_json::Value {
        let mut v: serde_json::Value = serde_json::from_str(&self.diagnostics_json()).unwrap_or_default();
        v["search_domains"] = self.search_domains.load().len().into();
        v["system_servers"] = server_kinds(&self.system_servers.load()).into();
        v["upstream"] = report_server(&self.upstream.load().describe()).into();
        v
    }

    pub fn diagnostics_json(&self) -> String {
        let c = &self.counters;
        let f = self.filters.load();
        let (up50, up99) = {
            let s = self.stats.lock();
            (s.upstream_latency.percentile(0.5), s.upstream_latency.percentile(0.99))
        };
        serde_json::json!({
            "uptime_s": clock::since_ms(self.started) / 1000,
            "network": *self.net_label.lock(),
            "search_domains": **self.search_domains.load(),
            "packets": c.packets.load(Ordering::Relaxed),
            "dns_queries": c.dns_queries.load(Ordering::Relaxed),
            "dropped": c.dropped.load(Ordering::Relaxed),
            "rst_sent": c.rst_sent.load(Ordering::Relaxed),
            "coalesced": c.coalesced.load(Ordering::Relaxed),
            "upstream_errors": c.upstream_errors.load(Ordering::Relaxed),
            "truncated": c.truncated.load(Ordering::Relaxed),
            "overload": c.overload.load(Ordering::Relaxed),
            "dns_requeried": c.dns_requeried.load(Ordering::Relaxed),
            "dns_resent": upstream::UDP_RESENT.load(Ordering::Relaxed),
            "network_names": c.network_names.load(Ordering::Relaxed),
            // Which resolver answers and how fast.
            "upstream": self.upstream.load().describe(),
            "upstream_latency": {"p50_us": up50, "p99_us": up99},
            "cache_entries": self.cache.lock().len(),
            "list_rules": f.lists.len(),
            "user_rules": f.user.len(),
            "system_servers": self.system_servers.load().iter().map(|s| s.to_string()).collect::<Vec<_>>(),
            "efficiency_cpus": *self.efficiency_cpus.lock(),
            "has_v4": self.has_v4.load(Ordering::Relaxed),
            "has_v6": self.has_v6.load(Ordering::Relaxed),
            "problems": self.health.lock().counts_json(),
        })
        .to_string()
    }
}

/// The app's built-in encrypted DNS servers (`Upstreams.kt`): named in full in a report.
const BUILTIN_SERVERS: &[&str] = &["cloudflare-dns.com", "dns.quad9.net", "dns.google", "unfiltered.adguard-dns.com", "one.one.one.one"];

/// Returns `host` as it is for a built-in resolver, or only its provider domain (`*.example`)
/// for a custom server whose subdomains can hold the user's profile or dynamic-DNS name.
pub(crate) fn redact_host(host: &str) -> String {
    let host = host.trim_start_matches('[').trim_end_matches(']').trim_end_matches('.').to_ascii_lowercase();
    if BUILTIN_SERVERS.contains(&host.as_str()) {
        return host;
    }
    let text = |b: &[u8]| String::from_utf8_lossy(b).into_owned();
    let suffix = psl::suffix(host.as_bytes()).filter(|s| s.is_known());
    let shown = match (suffix, psl::domain(host.as_bytes())) {
        (Some(s), _) if s.typ() == Some(psl::Type::Private) => text(s.as_bytes()),
        (_, Some(d)) if d.as_bytes() != host.as_bytes() => text(d.as_bytes()),
        (Some(s), _) => text(s.as_bytes()),
        _ => "?".into(),
    };
    format!("*.{shown}")
}

/// Replaces any occurrence of a custom resolver's `host` in `text` (case-insensitively) with
/// [`redact_host`], so TLS certificate errors never carry a user's profile name into reports.
pub(crate) fn scrub_host(text: &str, host: &str) -> String {
    let needle = host.trim_start_matches('[').trim_end_matches(']').trim_end_matches('.').to_ascii_lowercase();
    if needle.is_empty() || BUILTIN_SERVERS.contains(&needle.as_str()) {
        return text.to_string();
    }
    let lower = text.to_ascii_lowercase();
    if !lower.contains(&needle) {
        return text.to_string();
    }
    let replacement = redact_host(&needle);
    let mut out = String::with_capacity(text.len());
    let mut at = 0;
    while let Some(pos) = lower[at..].find(&needle) {
        out.push_str(&text[at..at + pos]);
        out.push_str(&replacement);
        at += pos + needle.len();
    }
    out.push_str(&text[at..]);
    out
}

/// What a report says of the resolver [`Upstream::describe`](upstream::Upstream::describe)
/// names ("doh dns.example"): a built-in server as it is; any other host only as its provider's
/// domain. Private DNS services put the user's profile in the host (`abc123.dns.nextdns.io`:
/// `*.nextdns.io`), and a server under a dynamic-DNS or hosting name has
/// the user's own name there (`dns.myname.duckdns.org`: `*.duckdns.org`, the suffix itself
/// when it is one anyone can register under).
fn report_server(described: &str) -> String {
    let Some((kind, host)) = described.split_once(' ') else { return described.to_string() };
    format!("{kind} {}", redact_host(host))
}

/// "local" or "public" for each resolver: what a report may say about them.
fn server_kinds(servers: &[std::net::SocketAddr]) -> Vec<&'static str> {
    servers.iter().map(|s| if cache::is_local(&s.ip()) { "local" } else { "public" }).collect()
}

/// True if `d` is itself a public suffix (`co.uk`, `github.io`), by the Public Suffix List.
fn public_suffix(d: &str) -> bool {
    psl::suffix(d.as_bytes()).is_some_and(|s| s.is_known() && s.as_bytes() == d.as_bytes())
}

/// True if `host` is `domain` or a name under it.
fn under_domain(host: &str, domain: &str) -> bool {
    host == domain || (host.len() > domain.len() && host.ends_with(domain) && host.as_bytes()[host.len() - domain.len() - 1] == b'.')
}

/// True if a DNS answer holds an address on the public internet.
fn holds_public_address(r: &[u8]) -> bool {
    dns::inspect(r).is_some_and(|i| i.addrs.iter().any(|ip| !cache::is_local(ip) && !ip.is_unspecified() && !ip.is_multicast()))
}

/// How long a network name with a public address waits for the encrypted resolver's answer.
const NETWORK_NAME_CHECK: std::time::Duration = std::time::Duration::from_millis(1000);

/// True if a DNS answer is a success that holds a usable address (a CNAME alone, its target
/// unresolved, or a filtering resolver's 0.0.0.0 would leave the lookup with none).
fn has_answers(r: &[u8]) -> bool {
    dns::rcode_of(r) == dns::RCODE_NOERROR && dns::inspect(r).is_some_and(|i| i.addrs.iter().any(|a| !a.is_unspecified()))
}

/// A name in the reverse zone of a private, link-local or carrier-grade NAT range
/// (`5.1.168.192.in-addr.arpa`, `….d.f.ip6.arpa`): only the network's resolvers can answer it.
fn private_reverse_zone(name: &str) -> bool {
    if let Some(rest) = name.strip_suffix(".in-addr.arpa") {
        let o: Vec<u8> = rest.rsplit('.').map_while(|l| l.parse().ok()).collect();
        return match o.as_slice() {
            [10, ..] | [192, 168, ..] | [169, 254, ..] => true,
            [172, b, ..] => (16..=31).contains(b),
            [100, b, ..] => (64..=127).contains(b),
            _ => false,
        };
    }
    if let Some(rest) = name.strip_suffix(".ip6.arpa") {
        let n: Vec<&str> = rest.rsplit('.').collect();
        return matches!(n.as_slice(), ["f", "c" | "d", ..] | ["f", "e", "8" | "9" | "a" | "b", ..]);
    }
    false
}

/// Removes stale `<stats>.<n>.tmp` files left if the process was killed before a rename.
fn remove_stale_temps(path: &str) {
    let p = std::path::Path::new(path);
    let Some(base) = p.file_name().and_then(|n| n.to_str()) else { return };
    let dir = match p.parent() {
        Some(d) if !d.as_os_str().is_empty() => d,
        _ => std::path::Path::new("."),
    };
    let prefix = format!("{base}.");
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if let Some(mid) = name.strip_prefix(&prefix).and_then(|s| s.strip_suffix(".tmp"))
            && !mid.is_empty()
            && mid.bytes().all(|b| b.is_ascii_digit())
        {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// The stats in `path`. A file that does not parse is kept as `.bad` rather than silently
/// overwritten later, which would lose 30 days of history with no trace.
fn load_stats(path: &str) -> stats::Stats {
    remove_stale_temps(path);
    let Ok(b) = std::fs::read(path) else { return stats::Stats::default() };
    match serde_json::from_slice::<stats::Stats>(&b) {
        Ok(s) => s,
        Err(e) => {
            log::warn!("stats file unreadable ({e}): kept as .bad, starting over");
            let _ = std::fs::rename(path, format!("{path}.bad"));
            stats::Stats::default()
        }
    }
}

/// Temp file + rename: a reader never sees half a file. One writer at a time, each with its own
/// temp name (with a shared one, the DNS thread and a proxy worker could interleave in it and
/// leave a corrupt file).
/// `seq`: the snapshot's number; an older snapshot arriving late is not written over a newer one.
fn write_atomic(writing: &Mutex<u64>, path: &str, bytes: &[u8], seq: u64) {
    let mut last = writing.lock();
    write_atomic_locked(&mut last, path, bytes, seq);
}

fn write_atomic_locked(last: &mut u64, path: &str, bytes: &[u8], seq: u64) {
    static N: AtomicU64 = AtomicU64::new(0);
    if seq != 0 && seq <= *last {
        return;
    }
    let tmp = format!("{path}.{}.tmp", N.fetch_add(1, Ordering::Relaxed));
    // On disk before the rename: a power cut right after it must not leave an empty file in
    // place of the history. A write that fails half-way (a full disk) leaves no temp file.
    let written = (|| {
        use std::io::Write as _;
        let mut f = std::fs::File::create(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        drop(f);
        std::fs::rename(&tmp, path)
    })();
    if written.is_ok() {
        *last = seq;
    } else {
        let _ = std::fs::remove_file(&tmp);
    }
}

/// Hands freed heap pages back to the kernel. Swapping in a new filter table or page engine
/// frees tens of MB at once, which the allocator would otherwise keep resident in the
/// always-on process.
pub fn release_free_memory() {
    #[cfg(target_os = "android")]
    {
        unsafe extern "C" {
            // bionic <malloc.h>; not exposed by the libc crate for Android.
            fn mallopt(param: libc::c_int, value: libc::c_int) -> libc::c_int;
        }
        // M_PURGE_ALL (Android 12+), falling back to M_PURGE.
        unsafe {
            if mallopt(-104, 0) == 0 {
                mallopt(-101, 0);
            }
        }
    }
}

pub fn local_day(tz_offset_s: i64) -> i64 {
    ((now_ms() / 1000) as i64 + tz_offset_s).div_euclid(86_400)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Release builds keep warnings: the recorder's log line names the kind, never the host or
    /// the detail (visited sites and pages).
    #[test]
    fn event_log_line_names_no_site() {
        struct Capture(std::sync::Mutex<Vec<String>>);
        impl log::Log for Capture {
            fn enabled(&self, _: &log::Metadata) -> bool {
                true
            }
            fn log(&self, r: &log::Record) {
                self.0.lock().unwrap().push(r.args().to_string());
            }
            fn flush(&self) {}
        }
        static CAPTURE: Capture = Capture(std::sync::Mutex::new(Vec::new()));
        log::set_logger(&CAPTURE).unwrap();
        log::set_max_level(log::LevelFilter::Warn);
        Shared::new(Config::default()).event(health::Kind::Passthrough, "visited.example", 3, "page /private-path");
        let lines = CAPTURE.0.lock().unwrap();
        assert!(lines.iter().any(|l| l.starts_with("Passthrough")), "{lines:?}");
        assert!(lines.iter().all(|l| !l.contains("visited.example") && !l.contains("private-path")), "{lines:?}");
    }

    /// An exported report names no search domain: not in its counters, not in the recorder's
    /// network event (the app's label is the network's kind only).
    #[test]
    fn report_names_no_search_domain() {
        let s = Shared::new(Config::default());
        s.set_network_info("Wi-Fi", vec!["campus.example.edu".into()]);
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let report = serde_json::json!({"engine": s.report_json(), "problems": s.health_json(256)}).to_string();
        assert!(!report.contains("campus.example.edu"), "{report}");
        assert_eq!(s.report_json()["search_domains"], 1);
        assert!(s.in_search_domain("lms.campus.example.edu"));
    }

    /// Without a network, DNS and connect failures are counted but kept as one event for the
    /// whole stretch, so they cannot push real problems out; once a network is back they are
    /// recorded again, and the stretch's event says how long it was and what failed.
    #[test]
    fn offline_failures_do_not_flood_the_recorder() {
        let s = Shared::new(Config::default());
        s.event(health::Kind::Passthrough, "bank.test", 1, "kept");
        for i in 0..1000 {
            s.dns_failure(health::Kind::DnsFailed, &format!("h{i}.test"), 1, "no upstream DNS servers");
        }
        for _ in 0..255 {
            s.offline_failure(health::Kind::ConnectFailed);
        }
        let h = s.health_json(300);
        assert_eq!(h["counts"]["dns_failed"], 1000);
        assert_eq!(h["counts"]["connect_failed"], 255);
        assert_eq!(h["events"].as_array().unwrap().len(), 2, "one offline stretch + the passthrough");
        assert_eq!(h["events"][0]["k"], "network_lost");
        s.set_network_info("Wi-Fi", vec!["lan".into(), "campus.example.edu".into()]);
        s.set_network(vec!["192.168.1.1:53".parse().unwrap()], true, false, 7);
        let h = s.health_json(300);
        let lost = h["events"].as_array().unwrap().iter().find(|e| e["k"] == "network_lost").unwrap().clone();
        assert_eq!(lost["detail"], "no network: 255 connections and 1000 DNS lookups failed");
        let detail = h["events"][0]["detail"].as_str().unwrap();
        assert!(detail.starts_with("Wi-Fi, dns=local"), "{}", h["events"][0]);
        assert!(!detail.contains('\u{b7}'), "no middle dot in what a report shows: {detail}");
        s.dns_failure(health::Kind::DnsFailed, "x.test", 1, "timeout");
        assert_eq!(s.health_json(300)["events"][0]["host"], "x.test");
        // Search domains: multi-label ones only, matched on label boundaries.
        assert!(s.in_search_domain("lms.campus.example.edu") && s.in_search_domain("campus.example.edu"));
        assert!(!s.in_search_domain("router.lan") && !s.in_search_domain("xcampus.example.edu"));
        // A second network: the event names both.
        s.set_network_info("Mobile data", Vec::new());
        s.set_network(vec!["10.0.0.53:53".parse().unwrap()], true, false, 8);
        assert!(s.health_json(1)["events"][0]["detail"].as_str().unwrap().starts_with("Wi-Fi → Mobile data"));
    }

    /// Neither the exported report nor the recorder's network event names
    /// the network's resolvers (a public one names the provider), only their kind.
    #[test]
    fn reports_name_no_resolver_address() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["198.51.100.53:53".parse().unwrap(), "192.168.1.1:53".parse().unwrap()], true, false, 7);
        let r = s.report_json();
        assert_eq!(r["system_servers"], serde_json::json!(["public", "local"]));
        let events = s.health_json(10).to_string();
        for text in [r.to_string(), events.clone()] {
            assert!(!text.contains("198.51.100") && !text.contains("192.168.1.1"), "{text}");
        }
        assert!(events.contains("dns=public,local"), "{events}");
    }

    /// The exported report names an encrypted DNS server the user typed only by its provider's
    /// domain: private services put the user's profile in the host. Built-in servers and the
    /// on-screen diagnostics keep the full name.
    #[test]
    fn reports_name_a_typed_dns_server_by_its_provider() {
        let report = |upstream| Shared::new(Config { upstream, ..Config::default() }).report_json()["upstream"].as_str().unwrap().to_string();
        let dot = |host: &str| upstream::UpstreamConfig::Dot { host: host.into(), port: 853, bootstrap: vec![] };
        let doh = |url: &str| upstream::UpstreamConfig::Doh { url: url.into(), bootstrap: vec![] };
        assert_eq!(report(dot("myphone-abc123.dns.nextdns.io")), "dot *.nextdns.io");
        assert_eq!(report(dot("abc123.d.adguard-dns.com")), "dot *.adguard-dns.com");
        assert_eq!(report(dot("dns.myname.duckdns.org")), "dot *.duckdns.org", "a name of one's own under a dynamic-DNS suffix");
        assert_eq!(report(doh("https://abc123.dns.controld.com/dns-query")), "doh *.controld.com");
        assert_eq!(report(dot("dns.quad9.net")), "dot dns.quad9.net", "built in");
        assert_eq!(report(dot("DNS.Quad9.net.")), "dot dns.quad9.net", "built in, however written");
        assert_eq!(report(doh("https://cloudflare-dns.com/dns-query")), "doh cloudflare-dns.com");
        let s = Shared::new(Config { upstream: dot("myphone-abc123.dns.nextdns.io"), ..Config::default() });
        assert!(s.diagnostics_json().contains("myphone-abc123.dns.nextdns.io"), "the screen keeps it");
    }

    /// A search domain that is a public suffix is ignored (it would take a
    /// whole public zone off encrypted DNS); a network's own domain under one is kept.
    #[test]
    fn public_suffixes_are_not_search_domains() {
        let s = Shared::new(Config::default());
        s.set_network_info("Wi-Fi", ["co.uk", "github.io", "Example.CO.UK.", "campus.example.edu", "example.test"].map(String::from).to_vec());
        for public in ["www.bbc.co.uk", "co.uk", "someone.github.io"] {
            assert!(!s.in_search_domain(public), "{public}");
        }
        for own in ["intranet.example.co.uk", "lms.campus.example.edu", "nas.example.test"] {
            assert!(s.in_search_domain(own), "{own}");
        }
        assert_eq!(s.search_domains.load().len(), 3);
    }

    /// An encrypted answer replaces the network's only when it holds an address: a CNAME alone
    /// (its target unresolved) would leave the lookup with none.
    #[test]
    fn only_an_encrypted_answer_with_an_address_wins() {
        let raw = dns::build_query(7, "app.corp.test", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        // Header, question, one answer record (A 1.2.3.4 here), then the OPT record if any.
        let mut a = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let opt = if q.edns { a.split_off(a.len() - 11) } else { Vec::new() };
        let l = a.len();
        a[l - 4..].copy_from_slice(&[1, 2, 3, 4]);
        let mut cname = a[..q.question_end].to_vec();
        let target = b"\x08internal\x04corp\x04test\x00";
        cname.extend_from_slice(&[0xC0, 0x0C, 0, 5, 0, 1, 0, 0, 1, 44, 0, target.len() as u8]);
        cname.extend_from_slice(target);
        cname.extend_from_slice(&opt);
        a.extend_from_slice(&opt);
        assert_eq!(dns::inspect(&a).unwrap().addrs, vec!["1.2.3.4".parse::<std::net::IpAddr>().unwrap()]);
        assert!(dns::inspect(&cname).is_some_and(|i| i.addrs.is_empty()), "a well-formed CNAME answer");
        assert!(!has_answers(&cname), "CNAME only");
        assert!(has_answers(&a));
        let blocked = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        assert!(!has_answers(&blocked), "a filtering resolver's 0.0.0.0 is no address");
    }

    /// The reverse zones only the network can answer.
    #[test]
    fn private_reverse_zones() {
        for n in [
            "5.1.168.192.in-addr.arpa",
            "1.0.0.10.in-addr.arpa",
            "10.in-addr.arpa",
            "9.9.20.172.in-addr.arpa",
            "1.1.254.169.in-addr.arpa",
            "1.0.64.100.in-addr.arpa",
            "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.d.f.ip6.arpa",
            "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.e.f.ip6.arpa",
        ] {
            assert!(private_reverse_zone(n), "{n}");
        }
        for n in [
            "8.8.8.8.in-addr.arpa",
            "1.0.15.172.in-addr.arpa",
            "1.0.32.172.in-addr.arpa",
            "1.168.192.in-addr.arpa.example",
            "192.in-addr.arpa",
            "8.8.4.4.in-addr.arpa",
            "1.0.0.2.ip6.arpa",
            "1.0.c.e.f.ip6.arpa",
            "example.com",
        ] {
            assert!(!private_reverse_zone(n), "{n}");
        }
    }

    /// Pause and resume leave markers in the query log; a timed pause that ran out ends at its
    /// own time.
    #[test]
    fn pause_markers_in_the_log() {
        let s = Shared::new(Config::default());
        let now = now_ms();
        let cfg = |until: u64| Config { paused_until_ms: until, ..Config::default() };
        s.set_config(cfg(u64::MAX));
        s.set_config(cfg(0));
        s.set_config(cfg(now - 5000));
        s.set_config(cfg(0));
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
        let kinds: Vec<&str> = log.iter().map(|e| e["a"].as_str().unwrap()).collect();
        assert_eq!(kinds, ["Paused", "Resumed", "Resumed"]);
        assert_eq!(log[2]["t"].as_u64(), Some(now - 5000));
    }

    /// A pause wakes the proxy's rule watchers only once the new config is in place: a watcher
    /// woken by it reads the pause, not the config it replaced. Holding the watch's value keeps
    /// the wake-up from being sent, so whatever config is stored while it waits is what a woken
    /// watcher would read; the bounded wait only ends a failing run.
    #[test]
    fn rules_watchers_woken_by_a_pause_read_the_new_config() {
        let s = Shared::new(Config::default());
        let rx = s.rules_watch.subscribe();
        let held = s.rules_watch.borrow();
        let setter = {
            let s = s.clone();
            std::thread::spawn(move || s.set_config(Config { paused_until_ms: u64::MAX, ..Config::default() }))
        };
        let t0 = std::time::Instant::now();
        while !s.config.load().paused() && t0.elapsed() < std::time::Duration::from_secs(10) {
            std::thread::yield_now();
        }
        assert!(s.config.load().paused(), "the rule watchers were woken before the new config was stored");
        drop(held);
        setter.join().unwrap();
        assert!(rx.has_changed().unwrap(), "the pause woke no watcher");
        assert!(!s.filtering_active(&s.config.load()));
    }

    /// The markers follow the boot clock as the pause does: a wall time already past a running
    /// pause's end neither drops its "Paused" marker nor dates its "Resumed" back to that end.
    #[test]
    fn pause_markers_follow_the_boot_clock() {
        let s = Shared::new(Config::default());
        let now = now_ms();
        s.set_config(Config { paused_until_ms: now - 3_600_000, pause_left_ms: Some(60_000), ..Config::default() });
        s.set_config(Config::default());
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
        let kinds: Vec<&str> = log.iter().map(|e| e["a"].as_str().unwrap()).collect();
        assert_eq!(kinds, ["Paused", "Resumed"]);
        assert!(log[1]["t"].as_u64().unwrap() >= now, "resumed now, not at the wall-clock end");
    }

    /// A record that read the config of a pause that ran out, and reaches the "Resumed" marker
    /// after the app sent a new pause, marks nothing: the pause it read was marked by that config
    /// (a second "Resumed", and none for the new pause's end).
    #[test]
    fn a_record_with_the_old_config_marks_no_second_resume() {
        let s = Shared::new(Config::default());
        // Long enough to be marked before it runs out, whatever else this machine is doing.
        s.set_config(Config { paused_until_ms: now_ms() + 60_000, pause_left_ms: Some(200), ..Config::default() });
        let stale = s.config.load_full();
        while clock::boot_ms() < stale.pause_until_boot {
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        // The config of a new pause comes in; it marks the first one's end and its own start.
        s.set_config(Config { paused_until_ms: u64::MAX, ..Config::default() });
        let kinds = |s: &Shared| -> Vec<String> {
            let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
            log.iter().map(|e| e["a"].as_str().unwrap().to_string()).collect()
        };
        s.resume_if_ran_out(&stale);
        assert_eq!(kinds(&s), ["Paused", "Resumed", "Paused"], "a second Resumed for the first pause");
        s.set_config(Config::default());
        assert_eq!(kinds(&s), ["Paused", "Resumed", "Paused", "Resumed"], "the new pause's end is not marked");
    }

    /// A pause the app re-sends with no wall-clock end (the wall time moved past it) but time left
    /// on the boot clock is the same pause: it still ends with "Resumed".
    #[test]
    fn a_pause_resent_without_its_wall_end_still_resumes() {
        let s = Shared::new(Config::default());
        let now = now_ms();
        s.set_config(Config { paused_until_ms: now + 60_000, pause_left_ms: Some(60_000), ..Config::default() });
        s.set_config(Config { paused_until_ms: 0, pause_left_ms: Some(30_000), ..Config::default() });
        assert!(s.config.load().paused(), "still paused");
        s.set_config(Config::default());
        assert!(!s.config.load().paused());
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
        let kinds: Vec<&str> = log.iter().map(|e| e["a"].as_str().unwrap()).collect();
        assert_eq!(kinds, ["Paused", "Resumed"]);
    }

    /// A timed pause that runs out is marked "Resumed" when the next lookup is recorded, so the
    /// marker comes before that lookup in the log, not when the app later sends a config.
    #[test]
    fn expired_pause_resumes_before_the_next_lookup() {
        let s = Shared::new(Config::default());
        s.set_config(Config { paused_until_ms: now_ms() + 60_000, pause_left_ms: Some(200), ..Config::default() });
        std::thread::sleep(std::time::Duration::from_millis(220));
        s.record("a.test", 1, 10, Action::Upstream, None, 100);
        s.set_config(Config::default());
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
        let kinds: Vec<&str> = log.iter().map(|e| e["a"].as_str().unwrap()).collect();
        assert_eq!(kinds, ["Paused", "Resumed", "Upstream"]);
        assert!(log[1]["t"].as_u64() <= log[2]["t"].as_u64());
    }

    /// DNS answers are told from the proxy's records by their query type, not by a latency
    /// above zero: a lookup answered in under a microsecond is still a DNS answer.
    #[test]
    fn instant_dns_answers_count_as_dns() {
        let s = Shared::new(Config::default());
        s.record("a.test", 1, 10, Action::Cache, None, 0);
        s.record("a.test", 1, 10, Action::Cache, None, 0);
        s.record("ads.test", 0, 10, Action::Filtered, None, 0);
        let st = s.stats.lock();
        assert_eq!((st.queries, st.dns_queries), (3, 2));
        drop(st);
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 10)).unwrap();
        assert_eq!(log.len(), 3, "DNS answers are each logged");
    }

    /// The pause end follows the boot clock: a wall time that moved past the end
    /// does not end it early, what is left of it decides.
    #[test]
    fn pause_follows_the_boot_clock() {
        let s = Shared::new(Config::default());
        let now = now_ms();
        let cfg = |until: u64, left: Option<u64>| Config { paused_until_ms: until, pause_left_ms: left, ..Config::default() };
        s.set_config(cfg(now - 1000, Some(60_000)));
        assert!(!s.filtering_active(&s.config.load()), "wall time says over, 60 s are left");
        s.set_config(cfg(now + 60_000, Some(0)));
        assert!(s.filtering_active(&s.config.load()), "nothing left: filtering");
        s.set_config(cfg(i64::MAX as u64, Some(i64::MAX as u64)));
        assert!(!s.filtering_active(&s.config.load()), "until Resume");
        s.set_config(cfg(now + 60_000, None));
        assert!(!s.filtering_active(&s.config.load()), "old apps: from the wall time");
        s.set_config(cfg(0, None));
        assert!(s.filtering_active(&s.config.load()));
    }

    /// Public answers count for the rebinding guard on the network they came from only.
    #[test]
    fn public_answers_are_per_network() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.168.1.1:53".parse().unwrap()], true, false, 1);
        let info = dns::ResponseInfo { addrs: vec!["93.184.216.34".parse().unwrap()], ..Default::default() };
        s.note_answer("lms.campus.test", &info);
        let private = dns::ResponseInfo { addrs: vec!["10.1.2.3".parse().unwrap()], ..Default::default() };
        s.note_answer("nas.campus.test", &private);
        assert!(s.saw_public_recently("lms.campus.test") && !s.saw_public_recently("nas.campus.test"));
        s.set_network(vec!["10.0.0.53:53".parse().unwrap()], true, false, 2);
        assert!(!s.saw_public_recently("lms.campus.test"), "learned on another network");
    }

    /// A new network whose resolver has the old one's address (two routers at 192.168.1.1)
    /// still drops the old network's local answers.
    #[test]
    fn same_resolver_address_on_a_new_network() {
        use crate::dns::*;
        let s = Shared::new(Config::default());
        let dns1: Vec<SocketAddr> = vec!["192.168.1.1:53".parse().unwrap()];
        s.set_network(dns1.clone(), true, false, 1);
        let raw = build_query(7, "router.lan", TYPE_A);
        let q = parse_query(&raw).unwrap();
        let nx = blocked_response(&raw, &q, BlockMode::NxDomain, 100);
        let k = cache::Key { name: "router.lan".into(), qtype: TYPE_A, qclass: CLASS_IN, do_bit: false };
        assert!(s.cache.lock().insert(k, &nx, &inspect(&nx).unwrap()));
        s.set_network(dns1.clone(), true, false, 1);
        assert_eq!(s.cache.lock().len(), 1, "same network: kept");
        s.set_network(dns1.clone(), true, false, 0);
        assert_eq!(s.cache.lock().len(), 1, "network lost: nothing to replace it yet");
        s.set_network(dns1, true, false, 2);
        assert_eq!(s.cache.lock().len(), 0, "another network behind the same resolver address");
    }

    /// The same resolvers in another order, or an address family showing up, keep the
    /// cache and log no network change; another resolver does.
    #[test]
    fn resolver_order_and_families_keep_the_cache() {
        use crate::dns::*;
        let s = Shared::new(Config::default());
        let a: SocketAddr = "192.168.1.1:53".parse().unwrap();
        let b: SocketAddr = "192.168.1.2:53".parse().unwrap();
        s.set_network(vec![a, b], true, false, 1);
        let raw = build_query(7, "router.lan", TYPE_A);
        let q = parse_query(&raw).unwrap();
        let nx = blocked_response(&raw, &q, BlockMode::NxDomain, 100);
        let k = cache::Key { name: "router.lan".into(), qtype: TYPE_A, qclass: CLASS_IN, do_bit: false };
        assert!(s.cache.lock().insert(k, &nx, &inspect(&nx).unwrap()));
        let changes = |s: &Shared| s.health_json(50)["counts"]["network_changed"].as_u64().unwrap();
        let before = changes(&s);
        s.set_network(vec![b, a], true, false, 1);
        s.set_network(vec![b, a], true, true, 1);
        assert_eq!((s.cache.lock().len(), changes(&s)), (1, before), "reorder and IPv6 arriving");
        s.set_network(vec!["10.0.0.1:53".parse().unwrap()], true, true, 1);
        assert_eq!((s.cache.lock().len(), changes(&s)), (0, before + 1), "another resolver");
    }

    /// Concurrent writers never leave a broken stats file; an unreadable one is kept as
    /// `.bad`.
    #[test]
    fn stats_writes_never_corrupt() {
        let dir = std::env::temp_dir().join(format!("aduster-stats-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("stats.json").to_string_lossy().to_string();
        let s = Shared::new(Config { stats_path: Some(path.clone()), ..Config::default() });
        std::thread::scope(|sc| {
            for t in 0..8 {
                let s = &s;
                sc.spawn(move || {
                    for i in 0..50 {
                        s.record(&format!("h{t}-{i}.test"), 1, -1, Action::Upstream, None, 10);
                        s.persist_stats();
                    }
                });
            }
        });
        let b = std::fs::read(&path).unwrap();
        assert!(serde_json::from_slice::<stats::Stats>(&b).is_ok());
        std::fs::write(&path, b"{broken").unwrap();
        let _ = Shared::new(Config { stats_path: Some(path.clone()), ..Config::default() });
        assert!(std::path::Path::new(&format!("{path}.bad")).exists());
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// The proxy's records are logged once per host, kind, app, page and minute; counted every time.
    #[test]
    fn proxy_records_are_logged_once_a_minute() {
        let s = Shared::new(Config::default());
        for _ in 0..20 {
            s.record("ads.test", 0, 10, Action::Filtered, None, 0);
        }
        s.record("ads.test", 0, 10, Action::Upstream, None, 0);
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 100)).unwrap();
        assert_eq!(log.len(), 2);
        assert_eq!(s.stats.lock().queries, 21);
    }

    /// The proxy's records (no DNS latency of their own) stay out of the latency histograms.
    #[test]
    fn proxy_records_are_not_timed() {
        let mut st = stats::Stats::default();
        st.add("a.test", -1, Action::Upstream, None);
        st.add("b.test", -1, Action::Blocked, None);
        st.add("c.test", -1, Action::Upstream, Some(5000));
        let r = st.report();
        assert_eq!(r["queries"], 3);
        assert!(r["latency"]["upstream_p50_us"].as_u64().unwrap() >= 4096, "{}", r["latency"]);
        assert_eq!(r["latency"]["local_p50_us"], 0);
    }

    /// `persist_stats` waits for a write already in flight on another thread even when nothing new
    /// is dirty, and loading stats cleans up stale `<stats>.<n>.tmp` files left by an earlier kill.
    #[test]
    fn persist_stats_waits_for_in_flight_write_and_cleans_stale_tmps() {
        let dir = std::env::temp_dir().join(format!("aduster-stats-wait-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("stats.json").to_string_lossy().to_string();

        // Repeat a few times so a concurrent `persist_stats` sees `dirty == false` while thread 1
        // is writing/syncing/renaming.
        for round in 0..5 {
            let p = dir.join(format!("stats-{round}.json")).to_string_lossy().to_string();
            let s = Shared::new(Config { stats_path: Some(p.clone()), ..Config::default() });
            for i in 0..500 {
                s.record(&format!("host-{i}.example.test"), 1, 1000, Action::Blocked, None, 10);
            }
            let s1 = s.clone();
            let t1 = std::thread::spawn(move || s1.persist_stats());
            // Wait until thread 1 has taken the snapshot (cleared `dirty`) and is writing.
            while s.stats.lock().dirty {
                std::hint::spin_loop();
            }
            // Must not return until thread 1's write + rename is complete on disk.
            s.persist_stats();
            let raw = std::fs::read(&p).expect("stats file must be complete when persist_stats returns");
            let parsed: stats::Stats = serde_json::from_slice(&raw).expect("stats file must parse");
            assert_eq!(parsed.queries, 500);
            t1.join().unwrap();
        }

        // Deterministic check: while thread 1 holds the write lock mid-write (with `dirty` already
        // cleared), `persist_stats` on thread 2 stays blocked until thread 1 finishes and renames.
        {
            let p = dir.join("stats-barrier.json").to_string_lossy().to_string();
            let s = Shared::new(Config { stats_path: Some(p.clone()), ..Config::default() });
            s.record("blocked.example.test", 1, 1000, Action::Blocked, None, 10);
            let (snap_path, snap_bytes, snap_seq) = s.stats_snapshot(false).unwrap();
            let held = std::sync::Arc::new(std::sync::Barrier::new(2));
            let release = std::sync::Arc::new(std::sync::Barrier::new(2));
            let done = std::sync::Arc::new(AtomicBool::new(false));
            let writing = s.stats_writing.clone();
            let (held1, release1) = (held.clone(), release.clone());
            let t1 = std::thread::spawn(move || {
                let mut last = writing.lock();
                held1.wait();
                release1.wait();
                write_atomic_locked(&mut last, &snap_path, &snap_bytes, snap_seq);
            });
            held.wait();
            let (s2, done2) = (s.clone(), done.clone());
            let t2 = std::thread::spawn(move || {
                s2.persist_stats();
                done2.store(true, Ordering::Release);
            });
            std::thread::sleep(std::time::Duration::from_millis(30));
            assert!(!done.load(Ordering::Acquire), "persist_stats must wait for the write in flight");
            release.wait();
            t2.join().unwrap();
            let raw = std::fs::read(&p).expect("file must exist once persist_stats returns");
            let parsed: stats::Stats = serde_json::from_slice(&raw).unwrap();
            assert_eq!(parsed.queries, 1);
            t1.join().unwrap();
        }

        // Pre-lock gap: an async snapshot cleared `dirty` but has not taken the write lock yet;
        // `persist_stats` writes current stats itself and the delayed snapshot does not overwrite.
        {
            let p = dir.join("stats-gap.json").to_string_lossy().to_string();
            let s = Shared::new(Config { stats_path: Some(p.clone()), ..Config::default() });
            s.record("first.example.test", 1, 1000, Action::Blocked, None, 10);
            let (old_path, old_bytes, old_seq) = s.stats_snapshot(false).unwrap();
            s.persist_stats();
            let parsed: stats::Stats = serde_json::from_slice(&std::fs::read(&p).unwrap()).unwrap();
            assert_eq!(parsed.queries, 1);
            s.record("second.example.test", 1, 1000, Action::Blocked, None, 10);
            s.persist_stats();
            // Delayed async write with `old_seq` arrives late and must be ignored.
            write_atomic(&s.stats_writing, &old_path, &old_bytes, old_seq);
            let parsed: stats::Stats = serde_json::from_slice(&std::fs::read(&p).unwrap()).unwrap();
            assert_eq!(parsed.queries, 2);
        }

        // Stale `<stats>.<n>.tmp` files are removed when stats load; unrelated files stay.
        let stale0 = dir.join("stats.json.0.tmp");
        let stale42 = dir.join("stats.json.42.tmp");
        let other = dir.join("other.tmp");
        let non_numeric = dir.join("stats.json.keep.tmp");
        let bad = dir.join("stats.json.bad");
        for f in [&stale0, &stale42, &other, &non_numeric, &bad] {
            std::fs::write(f, b"leftover").unwrap();
        }
        let _ = Shared::new(Config { stats_path: Some(path.clone()), ..Config::default() });
        assert!(!stale0.exists(), "stale stats.json.0.tmp must be removed");
        assert!(!stale42.exists(), "stale stats.json.42.tmp must be removed");
        assert!(other.exists(), "unrelated .tmp file must stay");
        assert!(non_numeric.exists(), "non-numeric .tmp file must stay");
        assert!(bad.exists(), ".bad file must stay");

        let _ = std::fs::remove_dir_all(&dir);
    }
    /// An old network's answer for one of its own names that lands between the network's new
    /// facts (search domains swapped, their names evicted) and its new resolvers is not kept:
    /// with an encrypted resolver it would be served fresh on the next network.
    #[test]
    fn an_old_network_answer_landing_during_the_move_is_not_kept() {
        let cfg = Config { upstream: upstream::UpstreamConfig::Doh { url: "https://dns.example/dns-query".into(), bootstrap: vec![] }, ..Config::default() };
        let s = Shared::new(cfg);
        s.set_network_info("Wi-Fi", vec!["hotspot.example".into()]);
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let asked_on = s.answer_generation.load(Ordering::Acquire);
        // The phone moves to mobile data: the app sends the network's facts in two steps.
        s.set_network_info("Mobile data", vec![]);
        // The old network's (forged) public answer for a name under its own domain lands now.
        let raw = dns::build_query(1, "www.hotspot.example", 1);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 66]);
        let info = dns::inspect(&resp).unwrap();
        let key = cache::Key { name: "www.hotspot.example".into(), qtype: 1, qclass: 1, do_bit: false };
        s.keep_answer(asked_on, &key, &resp, &info);
        s.set_network(vec!["198.51.100.53:53".parse().unwrap()], true, false, 8);
        let got = s.cache.lock().get(&key, 9, false, clock::boot_ms());
        assert!(matches!(got, cache::Lookup::Miss), "the old network's answer is still served on the new one");
    }

    /// The flag that lets the hot paths skip the episode lock always says what the lock holds:
    /// an episode begun while another ends is never left open with the flag down (every later
    /// end would return early and the event stay at 0 ms).
    #[test]
    fn the_episode_flag_follows_the_episode() {
        let s = Shared::new(Config::default());
        let done = std::sync::atomic::AtomicUsize::new(0);
        let mismatches = std::sync::atomic::AtomicUsize::new(0);
        std::thread::scope(|scope| {
            scope.spawn(|| {
                for _ in 0..20_000 {
                    s.end_episode();
                }
                done.fetch_add(1, Ordering::SeqCst);
            });
            scope.spawn(|| {
                for _ in 0..20_000 {
                    s.begin_episode();
                }
                done.fetch_add(1, Ordering::SeqCst);
            });
            scope.spawn(|| {
                while done.load(Ordering::SeqCst) < 2 {
                    let held = s.episode.lock();
                    if held.is_some() != s.in_episode.load(Ordering::Acquire) {
                        mismatches.fetch_add(1, Ordering::SeqCst);
                    }
                }
            });
        });
        assert_eq!(mismatches.load(Ordering::SeqCst), 0, "the flag disagreed with the episode it guards");
        s.end_episode();
        assert!(s.episode.lock().is_none() && !s.in_episode.load(Ordering::Acquire));
    }

    /// An answer the previous resolver gives after the user switched to another one is not
    /// kept: the switch emptied the cache because that resolver's answers may differ.
    #[test]
    fn a_switched_away_resolvers_late_answer_is_not_kept() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let asked_on = s.answer_generation.load(Ordering::Acquire);
        let doh = upstream::UpstreamConfig::Doh { url: "https://dns.example/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        s.set_config(Config { upstream: doh, ..Config::default() });
        let raw = dns::build_query(1, "www.blocked-by-isp.example", 1);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 66]);
        let info = dns::inspect(&resp).unwrap();
        let key = cache::Key { name: "www.blocked-by-isp.example".into(), qtype: 1, qclass: 1, do_bit: false };
        s.keep_answer(asked_on, &key, &resp, &info);
        assert!(matches!(s.cache.lock().get(&key, 9, false, clock::boot_ms()), cache::Lookup::Miss), "the old resolver's answer was kept");
        assert!(!s.saw_public_recently("www.blocked-by-isp.example"), "the old resolver's answer reached the rebinding guard");
    }

    /// An encrypted resolver's connections belong to a network, not to the network's list of
    /// resolvers: a new list on the same network (DHCP, another family) leaves them open, a
    /// different network, or none, closes them.
    #[test]
    fn a_new_resolver_list_on_the_same_network_keeps_encrypted_connections() {
        let doh = upstream::UpstreamConfig::Doh { url: "https://dns.example/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let s = Shared::new(Config { upstream: doh, ..Config::default() });
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let on_7 = s.upstream.load().network_number();
        s.set_network(vec!["192.0.2.54:53".parse().unwrap()], true, false, 7);
        assert_eq!(s.upstream.load().network_number(), on_7, "a new resolver list on the same network closed the connections");
        s.set_network(vec!["192.0.2.54:53".parse().unwrap()], true, true, 7);
        assert_eq!(s.upstream.load().network_number(), on_7);
        s.set_network(vec!["192.0.2.54:53".parse().unwrap()], true, true, 8);
        assert_eq!(s.upstream.load().network_number(), on_7 + 1, "another network keeps them");
        s.set_network(vec![], false, false, 0);
        assert_eq!(s.upstream.load().network_number(), on_7 + 2, "no network keeps them");
    }

    /// A plaintext resolver on loopback: counts the queries it gets, tells `asked` of the first,
    /// and answers every one with 203.0.113.9 once `go` is notified (at once when `go` is None).
    async fn plain_resolver(asked: Arc<tokio::sync::Notify>, go: Option<Arc<tokio::sync::Notify>>) -> (SocketAddr, Arc<std::sync::atomic::AtomicUsize>) {
        let server = Arc::new(tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let h = hits.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                h.fetch_add(1, Ordering::SeqCst);
                asked.notify_one();
                if let Some(go) = &go {
                    go.notified().await;
                }
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[203, 0, 113, 9]);
                server.send_to(&r, from).await.unwrap();
            }
        });
        (addr, hits)
    }

    /// With an encrypted resolver, a search-domain name asked of the network's resolvers when the
    /// phone moves to a network that does not own the name is not sent to that network's
    /// plaintext resolvers: the user chose an encrypted one.
    #[tokio::test]
    async fn a_network_name_in_flight_is_not_asked_in_plaintext_on_the_next_network() {
        // The encrypted resolver is not reachable (a closed loopback port): its answer is not the point.
        let doh = upstream::UpstreamConfig::Doh { url: "https://dns.example:9/dns-query".into(), bootstrap: vec!["127.0.0.1".parse().unwrap()] };
        let s = Shared::new(Config { upstream: doh, ..Config::default() });
        let (old_asked, old_go) = (Arc::new(tokio::sync::Notify::new()), Arc::new(tokio::sync::Notify::new()));
        let (old, _) = plain_resolver(old_asked.clone(), Some(old_go)).await;
        let (new, new_hits) = plain_resolver(Arc::new(tokio::sync::Notify::new()), None).await;
        s.set_network_info("Wi-Fi", vec!["corp.example".into()]);
        s.set_network(vec![old], true, false, 7);
        let q = dns::build_query(1, "app.corp.example", dns::TYPE_A);
        let lookup = {
            let s = s.clone();
            tokio::spawn(async move { s.upstream_exchange(&q, || true).await })
        };
        // The old network's resolver has the query and keeps it: now the phone moves.
        old_asked.notified().await;
        s.set_network_info("Mobile data", vec![]);
        s.set_network(vec![new], true, false, 8);
        let _ = lookup.await.unwrap();
        assert_eq!(new_hits.load(Ordering::SeqCst), 0, "the next network's plaintext resolver got a name it does not own");
    }

    /// The same move to a network that owns the name too (the same search domain): asked there,
    /// as without an encrypted resolver.
    #[tokio::test]
    async fn a_network_name_in_flight_is_asked_again_where_the_next_network_owns_it() {
        let doh = upstream::UpstreamConfig::Doh { url: "https://dns.example:9/dns-query".into(), bootstrap: vec!["127.0.0.1".parse().unwrap()] };
        let s = Shared::new(Config { upstream: doh, ..Config::default() });
        let (old_asked, old_go) = (Arc::new(tokio::sync::Notify::new()), Arc::new(tokio::sync::Notify::new()));
        let (old, _) = plain_resolver(old_asked.clone(), Some(old_go)).await;
        let (new, new_hits) = plain_resolver(Arc::new(tokio::sync::Notify::new()), None).await;
        s.set_network_info("Wi-Fi", vec!["corp.example".into()]);
        s.set_network(vec![old], true, false, 7);
        let q = dns::build_query(1, "app.corp.example", dns::TYPE_A);
        let lookup = {
            let s = s.clone();
            tokio::spawn(async move { s.upstream_exchange(&q, || true).await })
        };
        old_asked.notified().await;
        s.set_network(vec![new], true, false, 8);
        assert!(lookup.await.unwrap().is_ok());
        assert_eq!(new_hits.load(Ordering::SeqCst), 1);
    }

    /// Without any network an encrypted lookup fails at once instead of dialling the resolver
    /// (a dial that can only time out, 5 s per lookup).
    #[tokio::test]
    async fn an_encrypted_lookup_without_a_network_fails_at_once() {
        let doh = upstream::UpstreamConfig::Doh { url: "https://dns.test/dns-query".into(), bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        let s = Shared::new(Config { upstream: doh, ..Config::default() });
        let t0 = std::time::Instant::now();
        assert!(s.upstream_exchange(&dns::build_query(1, "a.test", dns::TYPE_A), || true).await.is_err());
        assert!(t0.elapsed() < std::time::Duration::from_millis(500), "took {:?}", t0.elapsed());
        assert_eq!(s.upstream.load().dial_failed_at(), 0, "dialled without a network");
    }

    /// Memory pressure frees memory only: an encrypted connection idle a moment stays open
    /// (every trim callback used to close it, and stats were written, while the user browsed).
    /// The screen going off still closes it.
    #[tokio::test]
    async fn trimming_memory_keeps_encrypted_connections() {
        let (doh, _) = upstream::testing::doh_answering(Some([1, 2, 3, 4])).await;
        let s = Shared::new(Config::default());
        s.upstream.store(Arc::new(doh));
        s.set_network(vec!["127.0.0.1:53".parse().unwrap()], true, false, 1);
        let q = dns::build_query(1, "a.test", dns::TYPE_A);
        s.upstream_exchange(&q, || true).await.unwrap();
        tokio::time::sleep(std::time::Duration::from_millis(2100)).await;
        s.trim_memory();
        s.upstream_exchange(&q, || true).await.unwrap();
        assert_eq!(s.upstream.load().dials(), 1, "trimming memory closed the connection");
        tokio::time::sleep(std::time::Duration::from_millis(2100)).await;
        s.screen_off();
        s.upstream_exchange(&q, || true).await.unwrap();
        assert_eq!(s.upstream.load().dials(), 2, "the screen going off keeps closing it");
    }

    /// While the screen is off, an encrypted connection goes as soon as no query is on it: at the
    /// screen-off itself, even one used a moment before (nothing else would close it before the
    /// phone sleeps), and after each query while it stays off, also when the engine started with
    /// the screen off (no screen-on came first). With the screen on, connections are kept.
    #[tokio::test]
    async fn connections_are_closed_after_their_query_while_the_screen_is_off() {
        let (doh, _) = upstream::testing::doh_answering(Some([1, 2, 3, 4])).await;
        let s = Shared::new(Config::default());
        s.upstream.store(Arc::new(doh));
        s.set_network(vec!["127.0.0.1:53".parse().unwrap()], true, false, 1);
        let q = dns::build_query(1, "a.test", dns::TYPE_A);
        let ask = || async { s.upstream_exchange(&q, || true).await.unwrap() };
        ask().await;
        s.screen_off();
        assert!(!s.upstream.load().has_connection(), "a connection used a moment before the screen went off stayed open");
        ask().await;
        assert!(!s.upstream.load().has_connection(), "a connection opened with the screen off stayed after its query");
        assert_eq!(s.upstream.load().dials(), 2);
        s.screen_on();
        ask().await;
        ask().await;
        assert_eq!(s.upstream.load().dials(), 3, "closed with the screen on");
        assert!(s.upstream.load().has_connection());
        s.screen_off();
        assert!(!s.upstream.load().has_connection(), "kept open at screen-off");
        // A resolver chosen while the screen is off closes its connections too.
        let mut cfg = (**s.config.load()).clone();
        cfg.upstream = UpstreamConfig::Dot { host: "dns.test".into(), port: 853, bootstrap: vec!["192.0.2.1".parse().unwrap()] };
        s.set_config(cfg);
        assert!(s.upstream.load().screen_is_off(), "the new resolver did not learn that the screen is off");
        s.screen_on();
        assert!(!s.upstream.load().screen_is_off());
    }

    /// A second page's block of a host already logged this minute gets its own Log row (the
    /// row the user allows the host from for that page); the same page's repeats do not.
    #[test]
    fn proxy_records_of_another_page_or_app_are_logged() {
        let s = Shared::new(Config::default());
        let rule = || ("||ads.test^".to_string(), "List".to_string());
        for _ in 0..5 {
            s.record_request("ads.test", 10, rule(), "news.test", "/a");
        }
        s.record_request("ads.test", 10, rule(), "shop.test", "/b");
        s.record_request("ads.test", 11, rule(), "shop.test", "/b");
        let log: Vec<serde_json::Value> = serde_json::from_str(&s.log_json(0, 100)).unwrap();
        assert_eq!(log.len(), 3, "{log:?}");
    }

    /// A network that reports no address family yet counts as having both, and saying so again
    /// is no change.
    #[test]
    fn a_repeated_unknown_family_report_is_no_change() {
        let s = Shared::new(Config::default());
        let server: std::net::SocketAddr = "192.0.2.53:53".parse().unwrap();
        s.set_network(vec![server], true, true, 1);
        assert!(!s.set_network(vec![server], false, false, 1), "unknown families are stored as both");
        assert!(s.set_network(vec![server], true, false, 1));
    }

    /// New search domains on the same network do not reset what the network generation guards:
    /// the rebinding guard's public answers stay, `net_watch` stays in step with
    /// `net_generation`, and the same domains in another order change nothing. An answer asked
    /// before the change is still not kept.
    #[test]
    fn new_search_domains_on_the_same_network_keep_the_rebinding_guard() {
        let s = Shared::new(Config::default());
        s.set_network_info("Wi-Fi", vec!["a.example".into(), "b.example".into()]);
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let raw = dns::build_query(1, "attacker.test", 1);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 66]);
        let info = dns::inspect(&resp).unwrap();
        s.note_answer("attacker.test", &info);
        let asked_on = s.answer_generation.load(Ordering::Acquire);
        s.set_network_info("Wi-Fi", vec!["b.example".into(), "a.example".into()]);
        assert_eq!(s.answer_generation.load(Ordering::Acquire), asked_on, "a reorder changed the domains");
        s.set_network_info("Wi-Fi", vec!["corp.example".into()]);
        assert!(s.saw_public_recently("attacker.test"), "the rebinding guard forgot a public answer");
        assert_eq!(*s.net_watch.borrow(), s.net_generation.load(Ordering::Acquire));
        let key = cache::Key { name: "attacker.test".into(), qtype: 1, qclass: 1, do_bit: false };
        s.keep_answer(asked_on, &key, &resp, &info);
        assert!(matches!(s.cache.lock().get(&key, 9, false, clock::boot_ms()), cache::Lookup::Miss), "an answer asked before the change was kept");
    }

    /// A search domain added on the same network takes its names out of the cache: they were
    /// answered as public names before and are the network's own now.
    #[test]
    fn an_added_search_domain_evicts_its_names() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 7);
        let raw = dns::build_query(1, "www.corp.example", 1);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 66]);
        let key = cache::Key { name: "www.corp.example".into(), qtype: 1, qclass: 1, do_bit: false };
        assert!(s.cache.lock().insert(key.clone(), &resp, &dns::inspect(&resp).unwrap()));
        s.set_network_info("Wi-Fi", vec!["corp.example".into()]);
        assert_eq!(s.cache.lock().len(), 0);
    }

    /// A flood of wildcard subdomain lookups does not evict an earlier public host from the
    /// rebinding guard; a network change clears it.
    #[test]
    fn subdomain_flood_does_not_evict_public_seen() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 1);
        let raw = dns::build_query(1, "rebind.attacker.test", 1);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 66]);
        let info = dns::inspect(&resp).unwrap();
        s.note_answer("rebind.attacker.test", &info);
        for i in 0..1000 {
            s.note_answer(&format!("p{i}.attacker.test"), &info);
        }
        assert!(s.saw_public_recently("rebind.attacker.test"), "flood evicted earlier public host");
        assert!(!s.saw_public_recently("never-seen.example"), "unseen host must not match");
        s.set_network(vec!["198.51.100.53:53".parse().unwrap()], true, false, 2);
        assert!(!s.saw_public_recently("rebind.attacker.test"), "network change must clear public_seen");
    }

    /// A flood of public names past what the filter can tell apart makes it say "not seen" for
    /// everything, instead of "seen" for names that were never answered publicly (which would turn
    /// a split-DNS name into a rebinding suspect): the caller then falls back to its own check.
    /// The window that was not flooded still answers.
    #[test]
    fn a_saturated_public_seen_stops_vouching() {
        let never = |p: &PublicSeen, now: u64| (0..2000).filter(|i| p.contains(&format!("never{i}.other.example"), 1, now)).count();
        let mut p = PublicSeen::new();
        p.insert("early.example", 1, 0);
        assert!(p.contains("early.example", 1, 0));
        for i in 0..60_000 {
            p.insert(&format!("n{i}.flood.example"), 1, 0);
        }
        assert_eq!(never(&p, 0), 0, "names never answered publicly were taken for seen");
        assert!(!p.contains("n7.flood.example", 1, 0), "a saturated window still vouched");
        // The next window starts clean, and the flooded one (now the previous) is left out.
        p.insert("later.example", 1, PUBLIC_SEEN_MS);
        assert!(p.contains("later.example", 1, PUBLIC_SEEN_MS));
        assert_eq!(never(&p, PUBLIC_SEEN_MS), 0, "the flooded window was trusted after the switch");
        assert!(!p.contains("early.example", 1, PUBLIC_SEEN_MS), "the flooded window vouched for a name");
        // The same name noted again and again does not fill it.
        let mut q = PublicSeen::new();
        for _ in 0..100_000 {
            q.insert("same.example", 1, 0);
        }
        assert!(q.contains("same.example", 1, 0), "repeats saturated the filter");
    }

    /// A TLS name-mismatch error on a custom encrypted resolver redacts the user's profile
    /// hostname before it reaches health events, so exported reports stay clean even after
    /// switching upstreams.
    #[tokio::test]
    async fn custom_upstream_hostname_is_redacted_in_report_errors() {
        let host = "myphone-abc123.dns.nextdns.io";
        let dot = upstream::testing::dot_mismatched_cert(host).await;
        let s = Shared::new(Config::default());
        s.upstream.store(Arc::new(dot));
        s.set_network(vec!["127.0.0.1:53".parse().unwrap()], true, false, 1);
        let q = dns::build_query(1, "example.com", dns::TYPE_A);
        let err = s.upstream_exchange(&q, || true).await.unwrap_err();
        let detail = err.to_string();
        assert!(!detail.contains("myphone-abc123"), "TLS error leaked custom hostname: {detail}");
        assert!(detail.contains("*.nextdns.io"), "expected redacted provider domain in: {detail}");
        s.dns_failure(health::Kind::DnsFailed, "example.com", 10, &detail);
        // Switch away to System upstream: the earlier health event must still stay redacted.
        s.upstream.store(Arc::new(upstream::Upstream::System));
        let report = s.report_health_json(32).to_string();
        assert!(!report.contains("myphone-abc123"), "exported problems leaked custom hostname: {report}");
        assert!(report.contains("*.nextdns.io"), "expected redacted domain in report: {report}");
    }

    /// Changing resolvers on the same network handle bumps `answer_generation` without touching
    /// `net_generation`, so in-flight answers from the replaced resolver are not kept in cache.
    #[test]
    fn same_network_resolver_change_rejects_prior_answers() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 1);
        let net_gen = s.net_generation.load(Ordering::Acquire);
        let asked_on = s.answer_generation.load(Ordering::Acquire);
        s.set_network(vec!["198.51.100.53:53".parse().unwrap()], true, false, 1);
        assert_eq!(s.net_generation.load(Ordering::Acquire), net_gen, "same handle must not bump net_generation");
        assert!(s.answer_generation.load(Ordering::Acquire) > asked_on, "resolver change must bump answer_generation");
        let raw = dns::build_query(1, "stale-resolver.example", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 9]);
        let info = dns::inspect(&resp).unwrap();
        let key = cache::Key { name: "stale-resolver.example".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        s.keep_answer(asked_on, &key, &resp, &info);
        assert!(matches!(s.cache.lock().get(&key, 2, false, clock::boot_ms()), cache::Lookup::Miss));
        assert!(!s.saw_public_recently("stale-resolver.example"));
    }

    /// A delayed public-history note carrying a prior `net_generation` must neither appear on the
    /// new network nor overwrite or clear entries recorded after the network switch.
    #[test]
    fn stale_net_generation_insert_cannot_contaminate_public_seen() {
        let s = Shared::new(Config::default());
        s.set_network(vec!["192.0.2.53:53".parse().unwrap()], true, false, 1);
        let gen1 = s.net_generation.load(Ordering::Acquire);
        let raw = dns::build_query(1, "split.example", dns::TYPE_A);
        let q = dns::parse_query(&raw).unwrap();
        let mut resp = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 300);
        let l = resp.len();
        let at = if q.edns { l - 11 - 4 } else { l - 4 };
        resp[at..at + 4].copy_from_slice(&[203, 0, 113, 10]);
        let info = dns::inspect(&resp).unwrap();

        // Switch network handle before the delayed note arrives.
        s.set_network(vec!["198.51.100.53:53".parse().unwrap()], true, false, 2);
        let gen2 = s.net_generation.load(Ordering::Acquire);
        assert!(gen2 > gen1);

        // Delayed insert from gen1 arrives before any gen2 insert.
        s.note_answer_on("split.example", &info, gen1);
        assert!(!s.saw_public_recently("split.example"), "old-gen note must not match on new network");

        // Record a legitimate gen2 public host, then deliver another stale gen1 note.
        s.note_answer_on("fresh.example", &info, gen2);
        assert!(s.saw_public_recently("fresh.example"));
        s.note_answer_on("late-old.example", &info, gen1);
        assert!(s.saw_public_recently("fresh.example"), "stale-gen insert must not clear current-gen public_seen");
        assert!(!s.saw_public_recently("late-old.example"), "stale-gen insert must be ignored");
    }
}
