//! Hostname resolution for the HTTPS filter, through the same upstream and cache as the tunnel
//! (so a DoH/DoT choice also applies to the filtered browsers, and answers are shared both ways).
//!
//! Apps behind the proxy never send DNS themselves, so this path must keep its own answers
//! fresh: an expired (stale) answer is used at once and refreshed in the background, the same
//! way the tunnel does it for everyone else.

use crate::cache::{FAILURE_STALE_MAX, Key, Lookup};
use crate::health::Kind;
use crate::{Shared, dns, upstream};
use std::io;
use std::net::IpAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

pub struct Resolved {
    pub addrs: Vec<IpAddr>,
    /// At least one family came from the cache (possibly stale); a connect failure may be worth
    /// a fresh lookup.
    pub cached: bool,
    /// Names the answer went through (CNAME chain), for cloaking checks.
    pub cnames: Vec<String>,
    /// The shortest TTL the resolver gave (as given, not what is left of it in the cache).
    /// Rebinding attacks answer with TTLs of a few seconds; split DNS rarely does.
    pub ttl: Option<u32>,
    /// Age of the oldest cached family (boot-clock ms; 0 when fetched now). An answer the
    /// CONNECT-time check fetched milliseconds ago is not worth a second lookup on a slow
    /// connect.
    pub age_ms: u64,
}

pub async fn resolve(shared: &Arc<Shared>, host: &str) -> io::Result<Vec<IpAddr>> {
    resolve_with(shared, host, false).await.map(|r| r.addrs)
}

/// `fresh` skips the cache (used after every cached address failed to connect).
pub async fn resolve_with(shared: &Arc<Shared>, host: &str, fresh: bool) -> io::Result<Resolved> {
    let bare = host.trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = bare.parse::<IpAddr>() {
        return Ok(Resolved { addrs: vec![ip], cached: false, cnames: Vec::new(), ttl: None, age_ms: 0 });
    }
    let name = host.trim_end_matches('.').to_ascii_lowercase();
    // Only ask for families the network can use: a v4-only Wi-Fi never needs AAAA; nor does
    // anyone while IPv4-only answers are on.
    let v4 = shared.has_v4.load(Ordering::Relaxed);
    let v6 = shared.has_v6.load(Ordering::Relaxed) && !shared.ipv4_only(&shared.config.load());
    let family = |qtype: u16| {
        let (s, n) = (shared.clone(), name.clone());
        let abandoned = Arc::new(AtomicBool::new(false));
        let a = abandoned.clone();
        (tokio::spawn(async move { lookup(&s, &n, qtype, fresh, &a).await }), abandoned)
    };
    let results = both_families(v4.then(|| family(dns::TYPE_A)), v6.then(|| family(dns::TYPE_AAAA))).await;
    let mut addrs = Vec::new();
    let mut cnames: Vec<String> = Vec::new();
    let mut cached = false;
    let mut ttl: Option<u32> = None;
    let mut age_ms = 0u64;
    let mut err = None;
    for r in results {
        match r {
            Ok((resp, c, t, age)) => {
                age_ms = age_ms.max(age);
                if let Some(info) = dns::inspect(&resp) {
                    // Only answers that carry addresses say anything about them.
                    if !info.addrs.is_empty()
                        && let Some(t) = t.or(info.ttl)
                    {
                        ttl = Some(ttl.map_or(t, |m| m.min(t)));
                    }
                    addrs.extend(info.addrs);
                    for n in info.cnames {
                        if !cnames.contains(&n) {
                            cnames.push(n);
                        }
                    }
                }
                cached |= c;
            }
            Err(e) => err = Some(e),
        }
    }
    addrs.retain(|ip| !ip.is_unspecified());
    if addrs.is_empty() {
        return Err(err.unwrap_or_else(|| io::Error::new(io::ErrorKind::NotFound, format!("no address for {name}"))));
    }
    Ok(Resolved { addrs, cached, cnames, ttl, age_ms })
}

/// One family's addresses and CNAME chain (`v6`: AAAA), from the cache or by joining the lookup
/// in flight (the family [`resolve_with`] did not wait for is usually still being asked when the
/// proxy's connect falls back to it). Its failure is only counted, as that lookup's is. The
/// lookup runs as its own task (as [`resolve_with`]'s): the caller is dropped when its connect
/// wins, and a lookup leading the upstream query would take every app joined to it down with it.
pub async fn resolve_family(shared: &Arc<Shared>, host: &str, v6: bool) -> io::Result<(Vec<IpAddr>, Vec<String>)> {
    if v6 && shared.ipv4_only(&shared.config.load()) {
        return Ok((Vec::new(), Vec::new()));
    }
    let name = host.trim_end_matches('.').to_ascii_lowercase();
    let qtype = if v6 { dns::TYPE_AAAA } else { dns::TYPE_A };
    let s = shared.clone();
    let task = tokio::spawn(async move { lookup(&s, &name, qtype, false, &AtomicBool::new(true)).await });
    let (resp, ..) = task.await.unwrap_or_else(|e| Err(io::Error::other(e)))?;
    let Some(info) = dns::inspect(&resp) else {
        return Ok((Vec::new(), Vec::new()));
    };
    let addrs = info.addrs.into_iter().filter(|ip| !ip.is_unspecified()).collect();
    Ok((addrs, info.cnames))
}

type Family = io::Result<(Vec<u8>, bool, Option<u32>, u64)>;
/// A family's lookup and its "nobody waits for it" flag.
type Pending = (tokio::task::JoinHandle<Family>, Arc<AtomicBool>);

/// How long the other family is waited for once one has addresses (RFC 8305 section 3's
/// resolution delay).
const OTHER_FAMILY_WAIT: std::time::Duration = std::time::Duration::from_millis(50);

/// The A and AAAA lookups' results, A first. Once one family has addresses, the other gets
/// [`OTHER_FAMILY_WAIT`] more (on a network with IPv6, waiting for a late or lost AAAA would
/// hold every new connection 0.7-3.5 s); a lookup not waited for still finishes and fills the
/// cache, and its failure is only counted (a DNS failure nobody felt is no problem to record).
async fn both_families(a: Option<Pending>, aaaa: Option<Pending>) -> Vec<Family> {
    let joined = |r: Result<Family, tokio::task::JoinError>| r.unwrap_or_else(|e| Err(io::Error::other(e)));
    let has_addrs = |r: &Family| r.as_ref().is_ok_and(|(resp, ..)| dns::inspect(resp).is_some_and(|i| i.addrs.iter().any(|ip| !ip.is_unspecified())));
    match (a, aaaa) {
        (Some((mut a, a_flag)), Some((mut aaaa, aaaa_flag))) => {
            let (first_is_a, first, mut other, other_flag) = tokio::select! {
                r = &mut a => (true, joined(r), aaaa, aaaa_flag),
                r = &mut aaaa => (false, joined(r), a, a_flag),
            };
            let second = if has_addrs(&first) {
                let s = tokio::time::timeout(OTHER_FAMILY_WAIT, &mut other).await.ok().map(joined);
                if s.is_none() {
                    other_flag.store(true, Ordering::Relaxed);
                }
                s
            } else {
                Some(joined(other.await))
            };
            match (first_is_a, second) {
                (true, s) => std::iter::once(first).chain(s).collect(),
                (false, Some(s)) => vec![s, first],
                (false, None) => vec![first],
            }
        }
        (Some((one, _)), None) | (None, Some((one, _))) => vec![joined(one.await)],
        (None, None) => Vec::new(),
    }
}

/// One family: the raw answer, whether it came from the cache, (from the cache) the TTL it was
/// stored with, and its age in ms (0 when fetched now). `abandoned`: nobody waits for it any
/// more, so a failure is counted, not recorded.
async fn lookup(shared: &Arc<Shared>, name: &str, qtype: u16, fresh: bool, abandoned: &AtomicBool) -> io::Result<(Vec<u8>, bool, Option<u32>, u64)> {
    if !dns::askable(name) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "not a DNS name"));
    }
    let key = Key { name: name.into(), qtype, qclass: dns::CLASS_IN, do_bit: false };
    if !fresh {
        let optimistic = shared.config.load().optimistic_cache;
        let now = crate::clock::boot_ms();
        let (cached, ttl, age) = {
            let mut c = shared.cache.lock();
            let r = c.get(&key, 0, optimistic, now);
            (r, c.ttl_of(&key), c.age_ms_of(&key, now).unwrap_or(0))
        };
        match cached {
            Lookup::Fresh(r, _) => return Ok((r, true, ttl, age)),
            Lookup::Stale(r, _) => {
                refresh_in_background(shared, key);
                return Ok((r, true, ttl, age));
            }
            Lookup::Miss => {}
        }
    }
    let t0 = Instant::now();
    match shared_exchange(shared, &key, &|| !abandoned.load(Ordering::Relaxed)).await {
        Ok(r) => Ok((r, false, None, 0)),
        Err(e) => {
            let ms = t0.elapsed().as_millis() as u32;
            let now = crate::clock::boot_ms();
            let (old, ttl, age) = {
                let mut c = shared.cache.lock();
                (c.get_stale_any(&key, 0, FAILURE_STALE_MAX, now).map(|(r, _)| r), c.ttl_of(&key), c.age_ms_of(&key, now).unwrap_or(0))
            };
            let failed = |k: Kind| {
                if abandoned.load(Ordering::Relaxed) {
                    shared.health.lock().count(k);
                } else {
                    shared.dns_failure(k, name, ms, &e.to_string());
                }
            };
            match old {
                Some(r) => {
                    failed(Kind::DnsStaleServed);
                    Ok((r, true, ttl, age))
                }
                None => {
                    failed(Kind::DnsFailed);
                    Err(e)
                }
            }
        }
    }
}

/// At most this many stale cache entries refreshed in the background at once on the proxy path.
pub(crate) const MAX_BG_REFRESHES: usize = 128;
/// At most this many distinct lookups in flight per answer generation in `shared.lookups`.
pub(crate) const MAX_LOOKUPS: usize = 512;
/// At most this many callers waiting on one coalesced lookup in `shared.lookups`.
pub(crate) const MAX_COALESCE_WAITERS: usize = 64;

/// Joining the upstream query for a name, or making it (see [`coalesce`]).
pub(crate) enum Coalesce {
    /// Another one is in flight: its answer comes here.
    Wait(tokio::sync::oneshot::Receiver<Result<Vec<u8>, String>>),
    /// This one makes it; whatever happens to it (even if it is dropped), the waiters are
    /// released.
    Lead(Lead),
    /// Too many lookups or waiters in flight at once.
    Overload,
}

pub(crate) struct Lead {
    shared: Arc<Shared>,
    key: (Key, u64),
    result: Option<Result<Vec<u8>, String>>,
}

impl Lead {
    /// Whether another lookup joined this one and waits for its answer.
    pub(crate) fn joined(&self) -> bool {
        self.shared.lookups.lock().get(&self.key).is_some_and(|w| !w.is_empty())
    }

    pub(crate) fn done(&mut self, r: &io::Result<Vec<u8>>) {
        self.result = Some(match r {
            Ok(v) => Ok(v.clone()),
            Err(e) => Err(e.to_string()),
        });
    }
}

impl Drop for Lead {
    fn drop(&mut self) {
        let waiters = self.shared.lookups.lock().remove(&self.key).unwrap_or_default();
        let r = self.result.take().unwrap_or_else(|| Err("lookup abandoned".into()));
        for w in waiters {
            let _ = w.send(r.clone());
        }
    }
}

/// One upstream query per name, type, and answer generation at a time, for the HTTPS filter's
/// lookups and the tunnel's queries alike: parallel lookups of the same name on the same
/// generation wait for the first one, while post-change lookups start fresh.
pub(crate) fn coalesce(shared: &Arc<Shared>, key: &Key, answer_gen: u64) -> Coalesce {
    let mut m = shared.lookups.lock();
    let k = (key.clone(), answer_gen);
    if let Some(waiters) = m.get_mut(&k) {
        if waiters.len() >= MAX_COALESCE_WAITERS {
            return Coalesce::Overload;
        }
        let (tx, rx) = tokio::sync::oneshot::channel();
        waiters.push(tx);
        return Coalesce::Wait(rx);
    }
    let same_gen = m.keys().filter(|(_, g)| *g == answer_gen).count();
    if same_gen >= MAX_LOOKUPS || m.len() >= MAX_LOOKUPS * 2 {
        return Coalesce::Overload;
    }
    m.insert(k.clone(), Vec::new());
    Coalesce::Lead(Lead { shared: shared.clone(), key: k, result: None })
}

/// `waited`: whether the caller still wants the answer (see [`Shared::upstream_exchange`]).
async fn shared_exchange(shared: &Arc<Shared>, key: &Key, waited: &(dyn Fn() -> bool + Sync)) -> io::Result<Vec<u8>> {
    let asked_on = shared.answer_generation.load(Ordering::Acquire);
    match coalesce(shared, key, asked_on) {
        Coalesce::Wait(rx) => match rx.await {
            // An app's query this joined got its server's SERVFAIL/REFUSED: a failure here too,
            // so an expired answer is used, as `exchange` does, instead of "no address" at once.
            Ok(Ok(r)) if matches!(dns::rcode_of(&r), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED) => {
                Err(io::Error::other(format!("upstream answered rcode {}", dns::rcode_of(&r))))
            }
            Ok(Ok(r)) => Ok(r),
            Ok(Err(e)) => Err(io::Error::other(e)),
            Err(_) => Err(io::Error::other("lookup abandoned")),
        },
        Coalesce::Lead(mut lead) => {
            let r = exchange(shared, key, asked_on, || waited() || lead.joined()).await;
            lead.done(&r);
            r
        }
        Coalesce::Overload => {
            shared.counters.overload.fetch_add(1, Ordering::Relaxed);
            Err(io::Error::other("too many lookups in flight"))
        }
    }
}

/// One upstream query; the answer goes into the shared cache.
async fn exchange(shared: &Arc<Shared>, key: &Key, asked_on: u64, waited: impl Fn() -> bool) -> io::Result<Vec<u8>> {
    let q = dns::build_query(upstream::rand_u16(), &key.name, key.qtype);
    let r = shared.upstream_exchange(&q, waited).await?;
    // The server could not answer now: a failure, so an expired answer is used instead (passed
    // on, a SERVFAIL would read as "no address" though a recent answer is at hand).
    if matches!(dns::rcode_of(&r), dns::RCODE_SERVFAIL | dns::RCODE_REFUSED) {
        return Err(io::Error::other(format!("upstream answered rcode {}", dns::rcode_of(&r))));
    }
    if let Some(info) = dns::inspect(&r) {
        shared.keep_answer(asked_on, key, &r, &info);
    }
    Ok(r)
}

fn refresh_in_background(shared: &Arc<Shared>, key: Key) {
    {
        let mut r = shared.refreshing.lock();
        if r.len() >= MAX_BG_REFRESHES || !r.insert(key.clone()) {
            return;
        }
    }
    // The name leaves the set whatever happens to the task: left there by a runtime stopping
    // mid-refresh, the name would never be refreshed in the background again.
    struct Refreshing(Arc<Shared>, Key);
    impl Drop for Refreshing {
        fn drop(&mut self) {
            self.0.refreshing.lock().remove(&self.1);
        }
    }
    let guard = Refreshing(shared.clone(), key);
    tokio::spawn(async move {
        if let Err(e) = shared_exchange(&guard.0, &guard.1, &|| false).await {
            log::debug!("refresh of {} failed: {e}", guard.1.name);
        }
        drop(guard);
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Config;
    use tokio::net::UdpSocket;

    /// Stale answers are served immediately and refreshed exactly once in the background; a
    /// failing upstream falls back to the old answer.
    #[tokio::test]
    async fn stale_refresh_and_failure_fallback() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let h = hits.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                h.fetch_add(1, Ordering::SeqCst);
                let q = dns::parse_query(&buf[..n]).unwrap();
                // A record 1.2.3.4 with TTL 1.
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 1);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[1, 2, 3, 4]);
                server.send_to(&r, from).await.unwrap();
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, false, 1);
        let a = resolve(&shared, "example.com").await.unwrap();
        assert_eq!(a, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        assert_eq!(hits.load(Ordering::SeqCst), 1, "v4-only network: no AAAA query");
        // Asked again at once (the proxy's connect after its CONNECT-time check): from the
        // cache and young, so no "stale address" lookup follows.
        let again = resolve_with(&shared, "example.com", false).await.unwrap();
        assert!(again.cached && again.age_ms < 1000);
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        tokio::time::sleep(std::time::Duration::from_millis(1100)).await;
        for i in 0..3 {
            let r = resolve_with(&shared, "example.com", false).await.unwrap();
            // The first stale hit is old; the background refresh may already have replaced it
            // for the next ones.
            assert!(r.cached && (i > 0 || r.age_ms >= 1000));
        }
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        assert_eq!(hits.load(Ordering::SeqCst), 2, "one background refresh for three stale hits");

        // Upstream gone: the stored answer is still used.
        shared.set_network(vec!["127.0.0.1:9".parse().unwrap()], true, false, 1);
        let r = resolve_with(&shared, "example.com", true).await.unwrap();
        assert!(r.cached && r.addrs == a);
        assert!(shared.health_json(10)["counts"]["dns_stale_served"].as_u64().unwrap() >= 1);
    }

    /// A name with a label longer than 63 bytes (or longer than 253 in all) is no DNS name: it
    /// is refused, not asked as the name cut at 63 bytes (whose answer was cached under the
    /// long one).
    #[tokio::test]
    async fn names_that_cannot_be_asked_are_refused() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let h = hits.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                h.fetch_add(1, Ordering::SeqCst);
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 60);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[1, 2, 3, 4]);
                server.send_to(&r, from).await.unwrap();
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, false, 1);
        let long_label = format!("{}.example.com", "a".repeat(64));
        let long_name = format!("{}example.com", "abcdefghi.".repeat(25));
        for name in [&long_label, &long_name] {
            assert!(resolve_with(&shared, name, false).await.is_err(), "{name}");
        }
        assert_eq!(hits.load(Ordering::SeqCst), 0, "nothing asked");
        let ok = format!("{}.example.com", "a".repeat(63));
        assert!(resolve_with(&shared, &ok, false).await.is_ok());
        assert_eq!(hits.load(Ordering::SeqCst), 1);
    }

    /// On an IPv6-only network without NAT64 (no IPv4 at all), the proxy's lookups ask AAAA
    /// alone, from the network's IPv6 resolver; address literals, of either family, are taken as
    /// they are with no lookup (CONNECT `[2001:db8::1]:443`, or an IPv4 literal that the
    /// platform's 464XLAT carries when the network has a NAT64 prefix).
    #[tokio::test]
    async fn ipv6_only_network_asks_aaaa_alone() {
        let server = UdpSocket::bind("[::1]:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let asked = Arc::new(parking_lot::Mutex::new(Vec::new()));
        let a2 = asked.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                a2.lock().push(q.qtype);
                // AAAA 64:ff9b::102:304 (a DNS64 address); an A query gets 0.0.0.0.
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                if q.qtype == dns::TYPE_AAAA {
                    let l = r.len();
                    let at = if q.edns { l - 11 - 16 } else { l - 16 };
                    r[at..at + 16].copy_from_slice(&[0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4]);
                }
                server.send_to(&r, from).await.unwrap();
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], false, true, 1);
        assert_eq!(resolve(&shared, "v6only.test").await.unwrap(), vec!["64:ff9b::102:304".parse::<IpAddr>().unwrap()]);
        assert_eq!(*asked.lock(), [dns::TYPE_AAAA], "no A query without IPv4");
        for (literal, ip) in [("[2001:db8::1]", "2001:db8::1"), ("2001:db8::1", "2001:db8::1"), ("192.0.2.1", "192.0.2.1")] {
            let r = resolve_with(&shared, literal, false).await.unwrap();
            assert_eq!(r.addrs, vec![ip.parse::<IpAddr>().unwrap()], "{literal}");
        }
        assert_eq!(asked.lock().len(), 1, "literals are never looked up");
    }

    /// On a network with both families, an AAAA answer 2 s late does not hold the
    /// lookup once A has addresses; the late answer still reaches the cache.
    #[tokio::test]
    async fn a_late_family_does_not_hold_the_lookup() {
        let server = std::sync::Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let late = q.qtype == dns::TYPE_AAAA;
                if !late {
                    let l = r.len();
                    let at = if q.edns { l - 11 - 4 } else { l - 4 };
                    r[at..at + 4].copy_from_slice(&[1, 2, 3, 4]);
                }
                let s = server.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(std::time::Duration::from_millis(if late { 2000 } else { 0 })).await;
                    s.send_to(&r, from).await.unwrap();
                });
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, true, 1);
        let t0 = Instant::now();
        let r = resolve_with(&shared, "dual.test", false).await.unwrap();
        assert!(t0.elapsed() < std::time::Duration::from_millis(300), "{:?}", t0.elapsed());
        assert_eq!(r.addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        tokio::time::sleep(std::time::Duration::from_millis(2300)).await;
        let k = Key { name: "dual.test".into(), qtype: dns::TYPE_AAAA, qclass: dns::CLASS_IN, do_bit: false };
        assert!(shared.cache.lock().ttl_of(&k).is_some(), "the late AAAA was cached");
    }

    /// The caller of [`resolve_family`] goes away (its connect won) while its lookup
    /// leads the upstream query; another lookup joined to it still gets the answer, and the
    /// cache holds it.
    #[tokio::test]
    async fn a_dropped_family_lookup_still_answers_its_waiters() {
        let server = std::sync::Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                let r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let s = server.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                    s.send_to(&r, from).await.unwrap();
                });
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, true, 1);
        let first = tokio::time::timeout(std::time::Duration::from_millis(100), resolve_family(&shared, "late6.test", true));
        let s2 = shared.clone();
        let waiter = async move {
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            resolve_family(&s2, "late6.test", true).await
        };
        let (dropped, joined) = tokio::join!(first, waiter);
        assert!(dropped.is_err(), "the first caller gave up");
        assert!(joined.is_ok(), "{joined:?}");
        let k = Key { name: "late6.test".into(), qtype: dns::TYPE_AAAA, qclass: dns::CLASS_IN, do_bit: false };
        assert!(shared.cache.lock().ttl_of(&k).is_some(), "the answer was cached");
    }

    /// An answer that came, but after more than a second, leaves an event.
    #[tokio::test]
    async fn a_late_answer_is_recorded() {
        let server = std::sync::Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                let r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let s = server.clone();
                // Every query for this name is answered 1.15 s late (the resend at 0.7 s too).
                let late = q.name == "slow.test";
                tokio::spawn(async move {
                    tokio::time::sleep(std::time::Duration::from_millis(if late { 1150 } else { 0 })).await;
                    s.send_to(&r, from).await.unwrap();
                });
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, false, 1);
        let _ = resolve_with(&shared, "fast.test", false).await;
        let _ = resolve_with(&shared, "slow.test", false).await;
        let h = shared.health_json(10);
        assert_eq!(h["counts"]["dns_slow"].as_u64(), Some(1), "{}", h["counts"]);
        assert!(h["events"].as_array().unwrap().iter().any(|e| e["host"] == "slow.test" && e["k"] == "dns_slow"), "{}", h["events"]);
    }

    /// The family nobody waited for (a resolver that never answers AAAA) is counted
    /// when it fails, not recorded as a 3.5 s DNS failure that pushes real events out.
    #[tokio::test]
    async fn an_unwaited_family_failure_is_only_counted() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let (n, from) = server.recv_from(&mut buf).await.unwrap();
                let q = dns::parse_query(&buf[..n]).unwrap();
                if q.qtype == dns::TYPE_AAAA {
                    continue;
                }
                let mut r = dns::blocked_response(&buf[..n], &q, dns::BlockMode::NullIp, 300);
                let l = r.len();
                let at = if q.edns { l - 11 - 4 } else { l - 4 };
                r[at..at + 4].copy_from_slice(&[1, 2, 3, 4]);
                server.send_to(&r, from).await.unwrap();
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, true, 1);
        let t0 = Instant::now();
        assert_eq!(resolve(&shared, "noaaaa.test").await.unwrap(), vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        assert!(t0.elapsed() < std::time::Duration::from_millis(300), "{:?}", t0.elapsed());
        tokio::time::sleep(std::time::Duration::from_millis(3900)).await;
        let h = shared.health_json(50);
        let events: Vec<String> = h["events"].as_array().unwrap().iter().map(|e| format!("{} {} {}", e["k"], e["host"], e["ms"])).collect();
        assert!(events.iter().all(|e| !e.contains("noaaaa.test")), "{events:?}");
        assert!(h["counts"]["dns_failed"].as_u64().unwrap_or(0) >= 1, "counted: {}", h["counts"]);
    }

    /// A burst of stale proxy lookups serves every expired answer at once while keeping
    /// concurrent background refreshes under [`MAX_BG_REFRESHES`].
    #[tokio::test]
    async fn proxy_background_refreshes_are_bounded() {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        let asked = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let s = server.clone();
        let a = asked.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            loop {
                let Ok((n, from)) = s.recv_from(&mut buf).await else { break };
                a.fetch_add(1, Ordering::SeqCst);
                let pkt = buf[..n].to_vec();
                let s2 = s.clone();
                tokio::spawn(async move {
                    tokio::time::sleep(std::time::Duration::from_millis(2000)).await;
                    let q = dns::parse_query(&pkt).unwrap();
                    let mut r = dns::blocked_response(&pkt, &q, dns::BlockMode::NullIp, 60);
                    let l = r.len();
                    let at = if q.edns { l - 11 - 4 } else { l - 4 };
                    r[at..at + 4].copy_from_slice(&[9, 9, 9, 9]);
                    let _ = s2.send_to(&r, from).await;
                });
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, false, 1);
        let n = MAX_LOOKUPS + 100;
        for i in 0..n {
            let name = format!("stale{i}.test");
            let raw = dns::build_query(1, &name, dns::TYPE_A);
            let q = dns::parse_query(&raw).unwrap();
            let mut r = dns::blocked_response(&raw, &q, dns::BlockMode::NullIp, 1);
            let l = r.len();
            let at = if q.edns { l - 11 - 4 } else { l - 4 };
            r[at..at + 4].copy_from_slice(&[1, 2, 3, 4]);
            let key = Key { name: name.into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
            shared.cache.lock().insert(key, &r, &dns::inspect(&r).unwrap());
        }
        tokio::time::sleep(std::time::Duration::from_millis(1100)).await;
        let mut tasks = Vec::with_capacity(n);
        for i in 0..n {
            let sh = shared.clone();
            tasks.push(tokio::spawn(async move { resolve_with(&sh, &format!("stale{i}.test"), false).await }));
        }
        for t in tasks {
            let res = t.await.unwrap().unwrap();
            assert_eq!(res.addrs, vec!["1.2.3.4".parse::<IpAddr>().unwrap()]);
        }
        for _ in 0..30 {
            if asked.load(Ordering::SeqCst) >= MAX_BG_REFRESHES {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(30)).await;
        }
        tokio::time::sleep(std::time::Duration::from_millis(150)).await;
        let peak = asked.load(Ordering::SeqCst);
        assert!(peak > 0 && peak <= MAX_BG_REFRESHES, "peak background refreshes {peak} exceeded {MAX_BG_REFRESHES}");
    }

    /// `coalesce` caps waiters per lookup and active keys per generation, while a newer
    /// generation is not blocked by draining pre-change lookups.
    #[test]
    fn coalesce_caps_waiters_and_keys() {
        let shared = Shared::new(Config::default());
        let k = Key { name: "one.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        let lead = match coalesce(&shared, &k, 1) {
            Coalesce::Lead(l) => l,
            _ => panic!("expected Lead"),
        };
        let mut waiters = Vec::new();
        for _ in 0..MAX_COALESCE_WAITERS {
            match coalesce(&shared, &k, 1) {
                Coalesce::Wait(rx) => waiters.push(rx),
                _ => panic!("expected Wait within cap"),
            }
        }
        assert!(matches!(coalesce(&shared, &k, 1), Coalesce::Overload), "waiter past cap must overload");
        drop(lead);
        drop(waiters);

        let mut leads = Vec::new();
        for i in 0..MAX_LOOKUPS {
            let ki = Key { name: format!("k{i}.test").into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
            match coalesce(&shared, &ki, 1) {
                Coalesce::Lead(l) => leads.push(l),
                _ => panic!("expected Lead {i}"),
            }
        }
        let extra = Key { name: "extra.test".into(), qtype: dns::TYPE_A, qclass: dns::CLASS_IN, do_bit: false };
        assert!(matches!(coalesce(&shared, &extra, 1), Coalesce::Overload), "key past cap on same gen must overload");
        // Newer generation is not starved by draining old-generation keys.
        assert!(matches!(coalesce(&shared, &extra, 2), Coalesce::Lead(_)), "new generation should lead");
        drop(leads);
    }

    /// `resolve_family` returns both the IP addresses and the CNAME chain from that exact answer,
    /// including for TTL-0 responses that are not cached.
    #[tokio::test]
    async fn resolve_family_returns_answer_cnames() {
        let server = std::sync::Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let addr = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 512];
            while let Ok((n, from)) = server.recv_from(&mut buf).await {
                let q = dns::parse_query(&buf[..n]).unwrap();
                // Build a TTL-0 CNAME -> A reply.
                let mut r = Vec::new();
                r.extend_from_slice(&q.id.to_be_bytes());
                r.extend_from_slice(&[0x81, 0x80, 0, 1, 0, 2, 0, 0, 0, 0]);
                let q_end = 12 + {
                    let mut p = 12;
                    while p < n && buf[p] != 0 {
                        p += 1 + buf[p] as usize;
                    }
                    (p + 1 + 4) - 12
                };
                r.extend_from_slice(&buf[12..q_end]);
                // CNAME: alias.test -> tracker.test (TTL 0)
                r.extend_from_slice(&[0xc0, 0x0c, 0, 5, 0, 1, 0, 0, 0, 0]);
                let target = b"\x07tracker\x04test\x00";
                r.extend_from_slice(&(target.len() as u16).to_be_bytes());
                let cname_off = r.len();
                r.extend_from_slice(target);
                // A: tracker.test -> 203.0.113.7 (TTL 0)
                r.extend_from_slice(&(0xc000u16 | cname_off as u16).to_be_bytes());
                r.extend_from_slice(&[0, 1, 0, 1, 0, 0, 0, 0, 0, 4, 203, 0, 113, 7]);
                let _ = server.send_to(&r, from).await;
            }
        });
        let shared = Shared::new(Config::default());
        shared.set_network(vec![addr], true, false, 1);
        let (addrs, cnames) = resolve_family(&shared, "alias.test", false).await.unwrap();
        assert_eq!(addrs, vec!["203.0.113.7".parse::<IpAddr>().unwrap()]);
        assert_eq!(cnames, vec!["tracker.test".to_string()]);
    }
}
