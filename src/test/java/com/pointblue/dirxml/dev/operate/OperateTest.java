package com.pointblue.dirxml.dev.operate;

import com.pointblue.dirxml.dev.deploy.DeployLog;
import com.pointblue.dirxml.dev.deploy.Environments;
import com.pointblue.dirxml.dev.deploy.Secrets;
import com.pointblue.dirxml.dev.deploy.Vault;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link Operate} against an in-memory {@link FakeEngine} (never a live
 * vault — {@link Vault} is {@code final}, so {@link Operate.Engine} is the seam).
 * The guarded test at the bottom is the only one that touches a real vault.
 */
public class OperateTest {

    private static final String DS_DN = "cn=driverset1,o=system";
    private static final String DRIVER = "Querytest";
    private static final String DRIVER_DN = "cn=" + DRIVER + "," + DS_DN;

    // from docs/spikes/operate.md: <driver-info driver-dn server-dn timestamp> with
    // <subscriber><cache><size>/<unprocessed-size>/transaction counts.
    private static final String DRIVER_INFO_XML =
        "<driver-info driver-dn=\"" + DRIVER_DN + "\" server-dn=\"cn=server1,o=system\" timestamp=\"20260909120000.000Z\">"
            + "<subscriber>"
            + "<cache><size>5</size><unprocessed-size>2</unprocessed-size></cache>"
            + "<last-reset-time>20260101000000.000Z</last-reset-time>"
            + "<reported-event-count>120</reported-event-count>"
            + "<post-event-transformation-count>118</post-event-transformation-count>"
            + "<post-input-transformation-count>115</post-input-transformation-count>"
            + "<command-count>110</command-count>"
            + "<command-result-count>110</command-result-count>"
            + "</subscriber>"
            + "<publisher><reported-event-count>0</reported-event-count></publisher>"
            + "</driver-info>";

    // A jvm-stats sample matching the spike's prose: heap total 3072 MB, used 390 MB.
    private static final String JVM_STATS_XML =
        "<jvm-stats>"
            + "<memory>"
            + "<heap><initial>256</initial><committed>512</committed><used>390</used><total>3072</total></heap>"
            + "<non-heap><initial>24</initial><committed>48</committed><used>40</used><total>64</total></non-heap>"
            + "</memory>"
            + "<threads><daemon>12</daemon><current>15</current><peak>20</peak></threads>"
            + "</jvm-stats>";

    // ---- a small in-memory fake of Operate.Engine ----------------------------------------

    static final class FakeEngine implements Operate.Engine {
        final Map<String, Vault.Entry> entries = new LinkedHashMap<>();
        final Map<String, List<Vault.Entry>> childrenOf = new LinkedHashMap<>();
        final Map<String, Integer> states = new LinkedHashMap<>();
        final Map<String, Integer> startOptions = new LinkedHashMap<>();
        final Map<String, List<Vault.Entry>> searches = new LinkedHashMap<>();   // filter -> entries
        final List<String> submitted = new java.util.ArrayList<>();                // the XDS documents submitCommand saw
        final List<String> queued = new java.util.ArrayList<>();                   // the XDS events queueEvent saw
        String submitAnswer = "";
        final Map<String, Map<String, List<byte[]>>> replaced = new LinkedHashMap<>();   // dn -> attr -> values
        final List<String> calls = new java.util.ArrayList<>();                           // the secret and log-event operations, as "op dn [detail]"

        /** When set, the next app-password call answers as if it had to delete a clear-text value first (-638). */
        boolean clearTextAppPassword;

        @Override
        public boolean setAppPassword(String dn, char[] value) {
            calls.add("setAppPassword " + dn + " " + value.length);
            boolean healed = clearTextAppPassword;
            clearTextAppPassword = false;
            return healed;
        }

        @Override
        public boolean clearAppPassword(String dn) {
            calls.add("clearAppPassword " + dn);
            boolean healed = clearTextAppPassword;
            clearTextAppPassword = false;
            return healed;
        }

        @Override
        public void setRemoteLoaderPassword(String dn, char[] value) {
            calls.add("setRemoteLoaderPassword " + dn + " " + value.length);
        }

        @Override
        public void setDriverObjectPassword(String dn, char[] value) {
            calls.add("setDriverObjectPassword " + dn + " " + value.length);
        }

        /** {driver object, application, Remote Loader}; null: the engine cannot say. */
        boolean[] passwordsState;

        @Override
        public boolean[] passwordsState(String dn) {
            if (passwordsState == null) {
                throw new UnsupportedOperationException("passwordsState");
            }
            return passwordsState;
        }

        @Override
        public void setMutualAuthKeyPassword(String dn, char[] value) {
            calls.add("setMutualAuthKeyPassword " + dn + " " + value.length);
        }

        @Override
        public void setMutualAuthKeystorePassword(String dn, char[] value) {
            calls.add("setMutualAuthKeystorePassword " + dn + " " + value.length);
        }

        @Override
        public void clearRemoteLoaderPassword(String dn) {
            calls.add("clearRemoteLoaderPassword " + dn);
        }

        @Override
        public void clearMutualAuthKeyPassword(String dn) {
            calls.add("clearMutualAuthKeyPassword " + dn);
        }

        @Override
        public void clearMutualAuthKeystorePassword(String dn) {
            calls.add("clearMutualAuthKeystorePassword " + dn);
        }

        String activation = "";
        String serverDriverSet = null;
        final Map<String, Integer> privileges = new LinkedHashMap<>();   // "object|trustee|attr" -> bits

        @Override
        public String viewActivation(String driverSetDn) {
            return activation;
        }

        @Override
        public void applyActivation(String driverSetDn, byte[] credential) {
            calls.add("applyActivation " + driverSetDn + " " + credential.length);
        }

        @Override
        public String serverDriverSet() {
            return serverDriverSet;
        }

        @Override
        public int effectivePrivileges(String objectDn, String trusteeDn, String attribute) {
            Integer v = privileges.get(objectDn + "|" + trusteeDn + "|" + attribute);
            if (v == null) {
                throw new RuntimeException("no rights recorded for " + attribute);
            }
            return v;
        }

        @Override
        public void setLogEvents(String dn, int[] eventIds) {
            calls.add("setLogEvents " + dn + " " + java.util.Arrays.toString(eventIds));
            put(entries.get(dn), "DirXML-LogEvents", java.util.Arrays.stream(eventIds).mapToObj(String::valueOf).toList());
        }

        @Override
        public void clearLogEvents(String dn) {
            calls.add("clearLogEvents " + dn);
            entries.get(dn).attrs.remove("DirXML-LogEvents");
        }

        @Override
        public String submitCommand(String driverDn, byte[] xds) {
            submitted.add(new String(xds, java.nio.charset.StandardCharsets.UTF_8));
            return submitAnswer;
        }

        @Override
        public void queueEvent(String driverDn, byte[] xds) {
            queued.add(new String(xds, java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public void setDriverStartOption(String dn, int option) {
            startOptions.put(dn, option);
        }

        @Override
        public List<Vault.Entry> search(String base, String filter, int scope) {
            return searches.getOrDefault(filter, List.of());
        }

        final Map<String, Vault.JobState> jobStates = new LinkedHashMap<>();
        final List<String> jobCalls = new ArrayList<>();

        @Override
        public void startJob(String jobDn) {
            jobCalls.add("start " + jobDn);
        }

        @Override
        public void abortJob(String jobDn) {
            jobCalls.add("abort " + jobDn);
        }

        @Override
        public Vault.JobState jobState(String jobDn) {
            Vault.JobState st = jobStates.get(jobDn);
            if (st == null) {
                throw new RuntimeException("no state for " + jobDn);
            }
            return st;
        }
        final Map<String, String> driverStats = new LinkedHashMap<>();
        final Map<String, List<String>> events = new LinkedHashMap<>();   // dn -> raw event element strings
        final Map<String, List<String>> namedPasswords = new LinkedHashMap<>();
        final List<String> deletedCalls = new ArrayList<>();
        String jvmStats = "";
        int engineVersion;
        RuntimeException failNextViewCache;
        RuntimeException failDeleteOnce;
        int waitForStateResultState = -1;   // if >=0, driverState() returns this after waitForState is called
        RuntimeException waitForStateThrows;

        static Vault.Entry entry(String dn, String cn, List<String> classes) {
            Vault.Entry e = newEntry(dn);
            put(e, "objectClass", classes);
            if (cn != null) {
                put(e, "cn", List.of(cn));
            }
            return e;
        }

        // Vault.Entry's constructor is package-private to `deploy`; its `attrs` field is public,
        // so only the construction needs reflection.
        static Vault.Entry newEntry(String dn) {
            try {
                Constructor<Vault.Entry> c = Vault.Entry.class.getDeclaredConstructor(String.class);
                c.setAccessible(true);
                return c.newInstance(dn);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }

        static void put(Vault.Entry e, String attr, List<String> values) {
            List<byte[]> bytes = new ArrayList<>();
            for (String v : values) {
                bytes.add(v.getBytes(StandardCharsets.UTF_8));
            }
            e.attrs.put(attr, bytes);
        }

        void setAttr(String dn, String attr, String value) {
            Vault.Entry e = entries.get(dn);
            put(e, attr, value == null ? List.of() : List.of(value));
        }

        public int driverState(String dn) {
            return states.getOrDefault(dn, Vault.STATE_STOPPED);
        }

        public int driverStartOption(String dn) {
            return startOptions.getOrDefault(dn, Vault.START_MANUAL);
        }

        public void startDriver(String dn) {
            states.put(dn, Vault.STATE_STARTING);
        }

        public void stopDriver(String dn) {
            states.put(dn, Vault.STATE_STOPPING);
        }

        public void restartDriver(String dn) {
            states.put(dn, Vault.STATE_STARTING);
        }

        public String waitForState(String dn, int wanted, int seconds) {
            if (waitForStateThrows != null) {
                throw waitForStateThrows;
            }
            int result = waitForStateResultState >= 0 ? waitForStateResultState : wanted;
            states.put(dn, result);
            return Vault.stateName(Vault.STATE_STARTING) + " → " + Vault.stateName(result);
        }

        public Vault.Entry read(String dn) {
            return entries.get(dn);
        }

        public List<Vault.Entry> children(String base) {
            return childrenOf.getOrDefault(base, List.of());
        }

        final List<String> deletedDns = new ArrayList<>();

        @Override
        public void add(String dn, List<String> objectClasses, Map<String, List<byte[]>> attrs) {
            Vault.Entry e = newEntry(dn);
            put(e, "objectClass", objectClasses);
            e.attrs.putAll(attrs);
            entries.put(dn, e);
        }

        @Override
        public void delete(String dn) {
            deletedDns.add(dn);
            entries.remove(dn);
        }

        public void replace(String dn, String attr, List<byte[]> values) {
            Vault.Entry e = entries.get(dn);
            if (values.isEmpty()) {
                e.attrs.remove(attr);
            } else {
                e.attrs.put(attr, values);
            }
        }

        public Operate.CachePage viewCache(String dn, int position, int count) {
            if (failNextViewCache != null) {
                RuntimeException e = failNextViewCache;
                failNextViewCache = null;
                throw e;
            }
            List<String> all = events.getOrDefault(dn, List.of());
            if (position >= all.size()) {
                return new Operate.CachePage("", position);
            }
            int end = Math.min(position + count, all.size());
            StringBuilder input = new StringBuilder();
            for (int i = position; i < end; i++) {
                input.append(all.get(i));
            }
            String xds = "<nds dtdversion=\"4.0\" ndsversion=\"8.x\"><source><product edition=\"Advanced\" version=\"4.8.7.0000\">DirXML</product>"
                + "<contact>NetIQ Corporation</contact></source><input>" + input + "</input></nds>";
            return new Operate.CachePage(xds, end);
        }

        public void deleteCacheEntries(String dn, int p2, int p3, String p4, int priority) {
            deletedCalls.add(p2 + "," + p3 + "," + p4 + "," + priority);
            if (failDeleteOnce != null) {
                RuntimeException e = failDeleteOnce;
                failDeleteOnce = null;
                throw e;
            }
            List<String> all = new ArrayList<>(events.getOrDefault(dn, List.of()));
            int count = p3 == 0 ? all.size() : p3;
            for (int i = 0; i < count && !all.isEmpty(); i++) {
                all.remove(0);
            }
            events.put(dn, all);
        }

        public void migrateApp(String dn, byte[] xds) {
        }

        public void resync(String dn, long sinceMillis) {
        }

        public int engineVersion() {
            return engineVersion;
        }

        public String driverStats(String dn, int arg) {
            return driverStats.getOrDefault(dn, "");
        }

        public String jvmStats(int a, int b) {
            return jvmStats;
        }

        public List<String> namedPasswords(String dn) {
            return namedPasswords.getOrDefault(dn, List.of());
        }

        public void setNamedPassword(String dn, String name, String displayName, char[] value) {
            namedPasswords.computeIfAbsent(dn, k -> new ArrayList<>()).add(name);
        }

        public void removeNamedPassword(String dn, String name) {
            List<String> l = namedPasswords.get(dn);
            if (l != null) {
                l.remove(name);
            }
        }
    }

    private FakeEngine fake;
    private Path tree;
    private Environments.Environment dev;
    private Environments.Environment stg;
    private Environments.Environment prd;

    @Before
    public void setup() throws IOException {
        fake = new FakeEngine();
        tree = Files.createTempDirectory("operate-test");
        dev = env("dev", Environments.Tier.DEV);
        stg = env("stg", Environments.Tier.STG);
        prd = env("prd", Environments.Tier.PRD);
    }

    private static Environments.Environment env(String name, Environments.Tier tier) throws IOException {
        // Environments.Environment's constructor is package-private (deploy); load it the same
        // way the real code does, from a tiny in-memory properties file.
        String props = name + ".url=ldaps://x:636\n" + name + ".bindDn=cn=x\n" + name + ".password=x\n"
            + name + ".driverSet=" + DS_DN + "\n" + name + ".tier=" + tier.name().toLowerCase() + "\n";
        Path f = Files.createTempFile("env-" + name, ".properties");
        Files.writeString(f, props);
        return Environments.load(f).get(name);
    }

    // ---- driverset.status / driver.status ------------------------------------------------

    @Test
    public void driversetStatusRendersATableSortedByName() {
        String dnB = "cn=Zeta," + DS_DN;
        String dnA = "cn=Alpha," + DS_DN;
        fake.childrenOf.put(DS_DN, List.of(
            FakeEngine.entry(dnB, "Zeta", List.of("Top", "DirXML-Driver")),
            FakeEngine.entry(dnA, "Alpha", List.of("Top", "DirXML-Driver")),
            FakeEngine.entry("cn=Library," + DS_DN, "Library", List.of("Top", "DirXML-Library"))));
        fake.entries.put(dnA, FakeEngine.entry(dnA, "Alpha", List.of("Top", "DirXML-Driver")));
        fake.entries.put(dnB, FakeEngine.entry(dnB, "Zeta", List.of("Top", "DirXML-Driver")));
        fake.states.put(dnA, Vault.STATE_RUNNING);
        fake.states.put(dnB, Vault.STATE_STOPPED);
        fake.startOptions.put(dnA, Vault.START_AUTO);
        fake.startOptions.put(dnB, Vault.START_MANUAL);
        fake.driverStats.put(dnA, DRIVER_INFO_XML);
        fake.setAttr(dnA, Vault.TRACE_LEVEL, "3");

        Operate.Result r = Operate.driversetStatus(fake, dev);
        assertTrue(r.ok);
        int posAlpha = r.text().indexOf("Alpha");
        int posZeta = r.text().indexOf("Zeta");
        assertTrue("Alpha (sorted first) should appear before Zeta", posAlpha >= 0 && posAlpha < posZeta);
        assertTrue(r.text().contains("running"));
        assertTrue(r.text().contains("5"));   // cache size parsed from DRIVER_INFO_XML
        assertTrue(r.json().contains("\"cacheSize\":\"5\""));
        assertTrue(r.json().contains("\"unprocessedSize\":\"2\""));
        // library is not a DirXML-Driver: excluded
        assertFalse(r.text().contains("Library"));
    }

    @Test
    public void driverStatusIncludesTraceNamedPasswordsAndRecentAudit() throws IOException {
        seedQuerytest();
        fake.namedPasswords.put(DRIVER_DN, new ArrayList<>(List.of("svc-a")));
        fake.setAttr(DRIVER_DN, Vault.TRACE_LEVEL, "3");
        fake.setAttr(DRIVER_DN, Vault.TRACE_FILE, "/tmp/t.log");

        DeployLog.Record rec = DeployLog.record("dev", "operate");
        rec.outcome = "ok";
        rec.detail = "driver.start '" + DRIVER + "': stopped → running";
        DeployLog.append(tree, rec);
        DeployLog.Record other = DeployLog.record("dev", "operate");
        other.outcome = "ok";
        other.detail = "driver.start 'OtherDriver': stopped → running";
        DeployLog.append(tree, other);

        Operate.Result r = Operate.driverStatus(fake, dev, DRIVER, tree);
        assertTrue(r.ok);
        assertTrue(r.text().contains("svc-a"));
        assertTrue(r.text().contains("/tmp/t.log"));
        assertTrue(r.text().contains("cache size      5 bytes"));
        assertTrue(r.text().contains("unprocessed     2 bytes"));
        assertTrue(r.text().contains("driver.start '" + DRIVER + "'"));
        assertFalse(r.text().contains("OtherDriver"));
    }

    private void seedQuerytest() {
        fake.entries.put(DRIVER_DN, FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver")));
        fake.states.put(DRIVER_DN, Vault.STATE_STOPPED);
        fake.startOptions.put(DRIVER_DN, Vault.START_MANUAL);
        fake.driverStats.put(DRIVER_DN, DRIVER_INFO_XML);
    }

    // ---- driver.start/stop/restart + audit -------------------------------------------------

    @Test
    public void startWritesAuditRecordOnDevWithoutYes() throws IOException {
        seedQuerytest();
        Operate.Result r = Operate.lifecycle(fake, dev, DRIVER, "start", 5, false, null, tree);
        assertTrue(r.ok);
        assertTrue(r.text().contains("stopped → running"));
        List<DeployLog.Record> log = DeployLog.read(tree, "dev");
        assertEquals(1, log.size());
        assertEquals("operate", log.get(0).operation);
        assertEquals("ok", log.get(0).outcome);
        assertTrue(log.get(0).detail.contains("driver.start '" + DRIVER + "'"));
        assertEquals(List.of(DRIVER), log.get(0).restarted);
    }

    @Test
    public void stopOnDevNeedsYes() throws IOException {
        seedQuerytest();
        fake.states.put(DRIVER_DN, Vault.STATE_RUNNING);
        Operate.Result refused = Operate.lifecycle(fake, dev, DRIVER, "stop", 5, false, null, tree);
        assertFalse(refused.ok);
        assertTrue(refused.text().contains("REFUSED"));
    }

    @Test
    public void startRefusalIsReportedPlainly() throws IOException {
        seedQuerytest();
        fake.waitForStateThrows = new Vault.VaultException(
            "driver " + DRIVER_DN + " started and stopped again — the engine refused it; check the driver trace", null);
        Operate.Result r = Operate.lifecycle(fake, dev, DRIVER, "start", 5, false, null, tree);
        assertFalse(r.ok);
        assertTrue(r.text().contains("the engine refused it"));
    }

    // ---- gating: table-driven over commands x tiers x flags --------------------------------

    @Test
    public void gatingMatchesTheSafeguardsTable() {
        // status/read-only: always free
        assertNull(Operate.gate(dev, Operate.OpClass.READ_ONLY, false, null));
        assertNull(Operate.gate(prd, Operate.OpClass.READ_ONLY, false, null));

        // LIGHT (start/restart/trace set|reset/secrets set|remove): dev free, stg needs --yes, prd needs --yes+confirm
        assertNull(Operate.gate(dev, Operate.OpClass.LIGHT, false, null));
        assertNotNull(Operate.gate(stg, Operate.OpClass.LIGHT, false, null));
        assertNull(Operate.gate(stg, Operate.OpClass.LIGHT, true, null));
        assertNotNull(Operate.gate(prd, Operate.OpClass.LIGHT, true, null));
        assertNotNull(Operate.gate(prd, Operate.OpClass.LIGHT, true, "wrong"));
        assertNull(Operate.gate(prd, Operate.OpClass.LIGHT, true, "prd"));

        // HEAVY (stop/resync/migrate): dev needs --yes, stg needs --yes, prd needs --yes+confirm
        assertNotNull(Operate.gate(dev, Operate.OpClass.HEAVY, false, null));
        assertNull(Operate.gate(dev, Operate.OpClass.HEAVY, true, null));
        assertNotNull(Operate.gate(stg, Operate.OpClass.HEAVY, false, null));
        assertNull(Operate.gate(stg, Operate.OpClass.HEAVY, true, null));
        assertNotNull(Operate.gate(prd, Operate.OpClass.HEAVY, true, null));
        assertNull(Operate.gate(prd, Operate.OpClass.HEAVY, true, "prd"));

        // CACHE_CLEAR: dev needs --yes only; stg/prd need --yes + --confirm
        assertNotNull(Operate.gate(dev, Operate.OpClass.CACHE_CLEAR, false, null));
        assertNull(Operate.gate(dev, Operate.OpClass.CACHE_CLEAR, true, null));
        assertNotNull(Operate.gate(stg, Operate.OpClass.CACHE_CLEAR, true, null));
        assertNull(Operate.gate(stg, Operate.OpClass.CACHE_CLEAR, true, "stg"));
        assertNotNull(Operate.gate(prd, Operate.OpClass.CACHE_CLEAR, true, null));
        assertNull(Operate.gate(prd, Operate.OpClass.CACHE_CLEAR, true, "prd"));
    }

    private static void assertNotNull(Object o) {
        org.junit.Assert.assertNotNull(o);
    }

    // ---- driver.cache view: paging and --out -----------------------------------------------

    @Test
    public void cacheViewPagesThroughTheWholeCacheAndWritesOutFiles() throws IOException {
        seedQuerytest();
        fake.events.put(DRIVER_DN, sampleEvents(5));

        // page size 2: exercises the nextToken-follows-until-empty loop
        Path out = tree.resolve("case-out");
        Operate.Result r = Operate.cacheView(fake, dev, DRIVER, 2, out);
        assertTrue(r.ok);
        assertTrue(r.text().startsWith("5 event(s)"));
        assertTrue(r.text().contains("event-id=evt-1"));
        assertTrue(r.text().contains("event-id=evt-5"));

        assertTrue(Files.isRegularFile(out.resolve("cache.xds")));
        assertTrue(Files.isRegularFile(out.resolve("input.xds")));
        assertTrue(Files.isRegularFile(out.resolve("README")));
        String cacheXds = Files.readString(out.resolve("cache.xds"));
        String inputXds = Files.readString(out.resolve("input.xds"));
        assertTrue(cacheXds.contains("evt-1"));
        assertTrue(cacheXds.contains("evt-5"));
        assertTrue(inputXds.contains("<nds dtdversion=\"4.0\">"));
        assertTrue(inputXds.contains("evt-1"));
        String readme = Files.readString(out.resolve("README"));
        assertTrue(readme.contains("driver.cache view"));
    }

    private static List<String> sampleEvents(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            out.add("<modify class-name=\"User\" src-dn=\"\\\\tree\\\\u" + i + "\" event-id=\"evt-" + i + "\"/>");
        }
        return out;
    }

    // ---- driver.cache clear: refuses without --yes, snapshots, deletes (0,size), verifies ----

    @Test
    public void cacheClearRefusesWithoutYes() throws IOException {
        seedQuerytest();
        fake.events.put(DRIVER_DN, sampleEvents(3));
        Operate.Result r = Operate.cacheClear(fake, stg, DRIVER, false, null, tree);
        assertFalse(r.ok);
        assertTrue(r.text().contains("3 event(s)"));
        assertTrue(r.text().contains("REFUSED"));
        assertTrue(fake.deletedCalls.isEmpty());
        assertEquals(3, fake.events.get(DRIVER_DN).size());   // untouched
    }

    @Test
    public void cacheClearSnapshotsDeletesAndVerifies() throws IOException {
        seedQuerytest();
        fake.events.put(DRIVER_DN, sampleEvents(4));
        Operate.Result r = Operate.cacheClear(fake, dev, DRIVER, true, null, tree);
        assertTrue(r.text(), r.ok);
        assertEquals(List.of("0,4,,0"), fake.deletedCalls);
        assertTrue(fake.events.getOrDefault(DRIVER_DN, List.of()).isEmpty());

        Path snapDir = tree.resolve("deploy-snapshots").resolve("dev");
        assertTrue(Files.isDirectory(snapDir));
        List<Path> snaps = Files.list(snapDir).toList();
        assertEquals(1, snaps.size());
        String snapText = Files.readString(snaps.get(0));
        assertTrue(snapText.contains("evt-1"));
        assertTrue(snapText.contains("evt-4"));

        List<DeployLog.Record> log = DeployLog.read(tree, "dev");
        assertEquals(1, log.size());
        assertEquals("ok", log.get(0).outcome);
        assertEquals(4, log.get(0).changes);
        assertTrue(log.get(0).snapshot.contains("deploy-snapshots"));
    }

    @Test
    public void cacheClearFallsBackToOneAtATimeWhenBulkDeleteFails() throws IOException {
        seedQuerytest();
        fake.events.put(DRIVER_DN, sampleEvents(2));
        fake.failDeleteOnce = new RuntimeException("Other");
        Operate.Result r = Operate.cacheClear(fake, dev, DRIVER, true, null, tree);
        assertTrue(r.text(), r.ok);
        // first call (0,2,...) fails, then the fallback issues (0,1,...) calls
        assertEquals(3, fake.deletedCalls.size());
        assertEquals("0,2,,0", fake.deletedCalls.get(0));
        assertEquals("0,1,,0", fake.deletedCalls.get(1));
        assertEquals("0,1,,0", fake.deletedCalls.get(2));
    }

    @Test
    public void cacheClearOnEmptyCacheIsANoOp() throws IOException {
        seedQuerytest();
        Operate.Result r = Operate.cacheClear(fake, prd, DRIVER, false, null, tree);
        assertTrue(r.ok);
        assertTrue(r.text().contains("already empty"));
    }

    // ---- driver.secrets --------------------------------------------------------------------

    @Test
    public void secretsSetReadsFromSecretsFileNeverFromAnArgument() throws IOException {
        seedQuerytest();
        Path secretsFile = Files.createTempFile("secrets", ".properties");
        Files.writeString(secretsFile, DRIVER + ".named.svc=s3cr3t\n");
        Secrets secrets = Secrets.load(secretsFile);

        Operate.Result r = Operate.secretsSet(fake, dev, DRIVER, "svc", secrets, false, false, null, tree);
        assertTrue(r.ok);
        assertFalse(r.text().contains("s3cr3t"));
        assertFalse(r.json().contains("s3cr3t"));
        assertTrue(fake.namedPasswords.get(DRIVER_DN).contains("svc"));

        List<DeployLog.Record> log = DeployLog.read(tree, "dev");
        assertEquals(List.of(DRIVER + ".named.svc"), log.get(0).secretsSet);
        assertFalse(log.get(0).detail.contains("s3cr3t"));
    }

    @Test
    public void secretsListAndRemove() throws IOException {
        seedQuerytest();
        fake.namedPasswords.put(DRIVER_DN, new ArrayList<>(List.of("svc")));
        Operate.Result list = Operate.secretsList(fake, dev, DRIVER);
        assertTrue(list.text().contains("svc"));
        assertFalse("an engine that cannot say lists names only", list.text().contains("driver object password"));
        fake.passwordsState = new boolean[] {true, false, true};
        list = Operate.secretsList(fake, dev, DRIVER);
        assertTrue(list.text(), list.text().contains("driver object password set, application password not set, Remote Loader password set"));
        assertTrue(list.json(), list.json().contains("\"driverObjectPassword\":true,\"applicationPassword\":false,\"remoteLoaderPassword\":true"));

        Operate.Result removed = Operate.secretsRemove(fake, dev, DRIVER, "svc", false, null, tree);
        assertTrue(removed.ok);
        assertFalse(fake.namedPasswords.get(DRIVER_DN).contains("svc"));
    }

    // ---- driver.trace: set/reset round trip -------------------------------------------------

    @Test
    public void traceSetThenResetRoundTrips() throws IOException {
        seedQuerytest();
        fake.setAttr(DRIVER_DN, Vault.TRACE_LEVEL, "1");
        fake.setAttr(DRIVER_DN, Vault.TRACE_FILE, "/var/log/orig.log");

        Operate.Result setResult = Operate.traceSet(fake, dev, DRIVER, 5, "/tmp/scratch.log", false, null, tree);
        assertTrue(setResult.ok);
        assertEquals("5", fake.entries.get(DRIVER_DN).string(Vault.TRACE_LEVEL));
        assertEquals("/tmp/scratch.log", fake.entries.get(DRIVER_DN).string(Vault.TRACE_FILE));

        Operate.Result resetResult = Operate.traceReset(fake, dev, DRIVER, false, null, tree);
        assertTrue(resetResult.text(), resetResult.ok);
        assertEquals("1", fake.entries.get(DRIVER_DN).string(Vault.TRACE_LEVEL));
        assertEquals("/var/log/orig.log", fake.entries.get(DRIVER_DN).string(Vault.TRACE_FILE));
    }

    @Test
    public void traceResetRefusesWithoutAPriorSet() throws IOException {
        seedQuerytest();
        Operate.Result r = Operate.traceReset(fake, dev, DRIVER, false, null, tree);
        assertFalse(r.ok);
        assertTrue(r.text().contains("REFUSED"));
    }

    // ---- engine.version / engine.stats ------------------------------------------------------

    @Test
    public void engineVersionDecodesThePackedInt() {
        fake.engineVersion = 1208418307;
        Operate.Result r = Operate.engineVersion(fake);
        assertTrue(r.ok);
        assertEquals("4.8.7.0 build 3\n", r.text());
        assertTrue(r.json().contains("\"version\":\"4.8.7.0 build 3\""));
    }

    @Test
    public void engineStatsParsesJvmAndDriverStats() {
        fake.jvmStats = JVM_STATS_XML;
        seedQuerytest();
        Operate.Result r = Operate.engineStats(fake, dev, List.of(DRIVER));
        assertTrue(r.ok);
        assertTrue(r.text().contains("used=390"));
        assertTrue(r.text().contains("total=3072"));
        assertTrue(r.text().contains("current=15"));
        assertTrue(r.text().contains("cache=5 bytes unprocessed=2 bytes"));
        assertTrue(r.text().contains("unprocessed=2"));
        assertTrue(r.json().contains("\"heapUsed\":\"390\""));
        assertTrue(r.json().contains("\"cacheSize\":\"5\""));
    }

    @Test
    public void jvmStatsParsingFromTheSpikeSample() {
        Operate.JvmStats s = Operate.parseJvmStats(JVM_STATS_XML);
        assertEquals("390", s.heapUsed);
        assertEquals("512", s.heapCommitted);
        assertEquals("3072", s.heapTotal);
        assertEquals("15", s.threadsCurrent);
        assertEquals("12", s.threadsDaemon);
        assertEquals("20", s.threadsPeak);
    }

    @Test
    public void jvmStatsParsingFailsSoftlyToQuestionMarks() {
        Operate.JvmStats s = Operate.parseJvmStats("not xml at all <<<");
        assertEquals("?", s.heapUsed);
        assertEquals("?", s.threadsPeak);
    }

    @Test
    public void cacheSizeParsingFromDriverInfo() {
        String[] sizes = Operate.parseCacheSizes(DRIVER_INFO_XML);
        assertEquals("5", sizes[0]);
        assertEquals("2", sizes[1]);
        assertEquals("?", Operate.parseCacheSizes("")[0]);
    }

    @Test
    public void cacheSizesArePrintedAsBytes() {
        assertEquals("465 bytes", Operate.bytes("465"));
        assertEquals("0 bytes", Operate.bytes("0"));
        assertEquals("?", Operate.bytes("?"));
        assertEquals("", Operate.bytes(""));
    }

    // ---- guarded live test (read-only) -------------------------------------------------------

    @Test
    public void liveDriversetAndDriverStatusReadOnly() throws IOException {
        Assume.assumeTrue("set -Dvault.url/.bindDn/.password/.driverSetDn (and vault.driver) to run",
            System.getProperty("vault.url") != null);
        Vault.Config cfg = new Vault.Config();
        cfg.url = System.getProperty("vault.url");
        cfg.bindDn = System.getProperty("vault.bindDn");
        cfg.password = System.getProperty("vault.password");
        String dsDn = System.getProperty("vault.driverSetDn");
        String driver = System.getProperty("vault.driver");
        Assume.assumeTrue("set -Dvault.driver=<driver cn>", driver != null);

        Environments.Environment liveEnv = liveEnv(dsDn, cfg);
        try (Vault v = Vault.connect(cfg)) {
            Operate.Engine engine = Operate.vaultEngine(v);
            Operate.Result status = Operate.driversetStatus(engine, liveEnv);
            assertTrue(status.ok);
            Operate.Result driverStatus = Operate.driverStatus(engine, liveEnv, driver, tree);
            assertTrue(driverStatus.ok);
        }
    }

    private static Environments.Environment liveEnv(String dsDn, Vault.Config cfg) throws IOException {
        String props = "live.url=" + cfg.url + "\nlive.bindDn=" + cfg.bindDn + "\nlive.password=" + cfg.password
            + "\nlive.driverSet=" + dsDn + "\nlive.tier=dev\n";
        Path f = Files.createTempFile("env-live", ".properties");
        Files.writeString(f, props);
        return Environments.load(f).get("live");
    }

    // ---- M1: driver.query and driver.health (docs/console-gaps.md §10) ----------------------------

    @Test
    public void driverQueryBuildsTheQueryVerbAndParsesTheInstances() throws Exception {
        FakeEngine fake = new FakeEngine();
        fake.entries.put(DRIVER_DN, FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver")));
        fake.states.put(DRIVER_DN, Vault.STATE_RUNNING);
        fake.submitAnswer = "<nds dtdversion=\"4.0\"><output><instance class-name=\"User\" src-dn=\"\\\\T\\\\data\\\\users\\\\jdoe\"><association>a1</association>"
            + "<attr attr-name=\"Surname\"><value>Doe</value></attr><attr attr-name=\"Group Membership\"><value>g1</value><value>g2</value></attr></instance>"
            + "<status level=\"success\"/></output></nds>";
        Operate.Query q = new Operate.Query();
        q.className = "User";
        q.searchAttrs.add("CN=jdoe");
        q.readAttrs.add("Surname");
        q.readAttrs.add("Group Membership");
        Operate.Result r = Operate.driverQuery(fake, env("dev", Environments.Tier.DEV), DRIVER, q, false, null, Files.createTempDirectory("op"));
        assertTrue(r.text(), r.ok);
        assertEquals(1, fake.submitted.size());
        String xds = fake.submitted.get(0);
        assertTrue(xds, xds.contains("<query event-id=\"dirxmldev-query\" scope=\"subtree\" class-name=\"User\">"));
        assertTrue(xds, xds.contains("<search-class class-name=\"User\"/>"));
        assertTrue(xds, xds.contains("<search-attr attr-name=\"CN\"><value>jdoe</value></search-attr>"));
        assertTrue(xds, xds.contains("<read-attr attr-name=\"Surname\"/><read-attr attr-name=\"Group Membership\"/>"));
        assertTrue(r.text(), r.text().contains("Group Membership = g1 | g2"));
        assertTrue(r.text(), r.text().contains("[a1]"));
        assertTrue(r.json(), r.json().contains("\"count\":1"));
        assertTrue(r.json(), r.json().contains("\"status\":\"success\""));
    }

    @Test
    public void driverQueryNeedsARunningDriverAndReadNoneIsAMatchTest() throws Exception {
        FakeEngine fake = new FakeEngine();
        fake.entries.put(DRIVER_DN, FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver")));
        fake.states.put(DRIVER_DN, Vault.STATE_STOPPED);
        Operate.Query q = new Operate.Query();
        q.scope = "entry";
        q.association = "a1";
        q.readAttrs.add("none");
        Operate.Result r = Operate.driverQuery(fake, env("dev", Environments.Tier.DEV), DRIVER, q, false, null, Files.createTempDirectory("op"));
        assertTrue(r.text(), !r.ok);
        assertTrue(r.text(), r.text().contains("needs a running driver"));
        assertTrue(fake.submitted.isEmpty());
        String xds = q.xds();
        assertTrue(xds, xds.contains("<association>a1</association><read-attr/>"));
        assertTrue(xds, !xds.contains("search-class"));
        assertEquals("data\\users\\jdoe", Operate.slashDn("cn=jdoe,ou=users,o=data"));
        assertEquals("data\\users\\a, b", Operate.slashDn("cn=a\\, b,ou=users,o=data"));
        assertEquals("data\\users", Operate.slashDn("data\\users"));
        Operate.Query byDn = new Operate.Query();
        byDn.destDn = "ou=users,o=data";
        assertTrue(byDn.xds(), byDn.xds().contains("dest-dn=\"data\\users\""));
    }

    private static final String HEALTH_STATUS = "<dirxml-ui><health-config-status><last-state><driver dn=\"" + DRIVER_DN + "\"><server dn=\"cn=s1,o=system\" last-state=\"yellow\"/></driver></last-state>"
        + "<custom-state unique-id=\"cs1\"><last-state><driver dn=\"" + DRIVER_DN + "\"><server dn=\"cn=s1,o=system\" last-state=\"true\"/></driver></last-state></custom-state></health-config-status></dirxml-ui>";
    private static final String MANIFEST = "<configuration-manifest><health-config><green><and><cache/></and><actions><start-driver/></actions></green><red><or/><actions><stop-driver/><send-email/></actions></red></health-config></configuration-manifest>";

    @Test
    public void driverHealthReadsTheLastStateTheConfigurationAndTheHealthJobs() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry d = FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver", "DirXML-uiExtensions"));
        FakeEngine.put(d, Operate.HEALTH_STATUS_ATTR, List.of(HEALTH_STATUS));
        FakeEngine.put(d, "DirXML-ConfigManifest", List.of(MANIFEST));
        fake.entries.put(DRIVER_DN, d);
        String jobDn = "cn=Driver Health," + DS_DN;
        Vault.Entry job = FakeEngine.entry(jobDn, "Driver Health", List.of("Top", "DirXML-Job"));
        FakeEngine.put(job, "XmlData", List.of("<job-aggregation><job-definition disabled=\"false\"><java-class>" + Operate.HEALTH_JOB_CLASS + "</java-class></job-definition></job-aggregation>"));
        FakeEngine.put(job, "DirXML-Scope", List.of(DRIVER_DN + "#0#<scope-def scope=\"entry\"/>"));
        fake.searches.put("(objectClass=DirXML-Job)", List.of(job));
        Operate.Result r = Operate.driverHealth(fake, env("dev", Environments.Tier.DEV), DRIVER);
        assertTrue(r.text(), r.ok);
        assertTrue(r.text(), r.text().contains("health status   yellow  on cn=s1,o=system"));
        assertTrue(r.text(), r.text().contains("custom state    cs1 = true"));
        assertTrue(r.text(), r.text().contains("health config   green: 1 condition group(s), 1 action(s)"));
        assertTrue(r.text(), r.text().contains("health config   red: 1 condition group(s), 2 action(s)"));
        assertTrue(r.text(), r.text().contains("health job      Driver Health, this driver in scope"));
        assertTrue(r.json(), r.json().contains("\"state\":\"yellow\""));
        assertTrue(r.json(), r.json().contains("\"inScope\":true"));
    }

    @Test
    public void driverHealthClearRemovesTheRecordedStatusAndSaysWhenThereIsNone() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry d = FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver"));
        FakeEngine.put(d, Operate.HEALTH_STATUS_ATTR, List.of(HEALTH_STATUS));
        fake.entries.put(DRIVER_DN, d);
        Operate.Result r = Operate.driverHealthClear(fake, env("dev", Environments.Tier.DEV), DRIVER, false, null, Files.createTempDirectory("op"));
        assertTrue(r.text(), r.ok);
        assertTrue(r.text(), r.text().contains("cleared"));
        assertTrue(d.string(Operate.HEALTH_STATUS_ATTR) == null);
        Operate.Result again = Operate.driverHealthClear(fake, env("dev", Environments.Tier.DEV), DRIVER, false, null, Files.createTempDirectory("op"));
        assertTrue(again.text(), again.ok);
        assertTrue(again.text(), again.text().contains("nothing to clear"));
        Operate.Result none = Operate.driverHealth(fake, env("dev", Environments.Tier.DEV), DRIVER);
        assertTrue(none.text(), none.text().contains("none recorded"));
        assertTrue(none.text(), none.text().contains("health job      none in the driver set"));
    }

    // ---- M2: secret kinds, the log level, migrate into the application (docs/console-gaps.md §11) ----

    private static Secrets secretsWith(String... kv) throws Exception {
        Path f = Files.createTempFile("secrets", ".properties");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) {
            sb.append(kv[i]).append('=').append(kv[i + 1]).append('\n');
        }
        Files.writeString(f, sb.toString());
        return Secrets.load(f);
    }

    @Test
    public void secretsSetAndRemoveDispatchByKind() throws Exception {
        FakeEngine fake = new FakeEngine();
        fake.entries.put(DRIVER_DN, FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver")));
        Secrets secrets = secretsWith(DRIVER + ".remote-loader-password", "rl1", DRIVER + ".mutual-auth-key-password", "k1",
            DRIVER + ".mutual-auth-keystore-password", "ks1", DRIVER + ".shim-auth-password", "sa1", DRIVER + ".driver-object-password", "drv1");
        Path tree = Files.createTempDirectory("op");
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        assertTrue(Operate.secretsSet(fake, env, DRIVER, "remote-loader", null, secrets, false, false, null, tree).ok);
        assertTrue(Operate.secretsSet(fake, env, DRIVER, "key", null, secrets, false, false, null, tree).ok);
        assertTrue(Operate.secretsSet(fake, env, DRIVER, "keystore", null, secrets, false, false, null, tree).ok);
        assertTrue(Operate.secretsSet(fake, env, DRIVER, "shim-auth", null, secrets, false, false, null, tree).ok);
        Operate.Result drv = Operate.secretsSet(fake, env, DRIVER, "driver-object", null, secrets, false, false, null, tree);
        assertTrue(drv.text(), drv.ok && drv.text().contains("set driver object password"));
        assertEquals(List.of("setRemoteLoaderPassword " + DRIVER_DN + " 3", "setMutualAuthKeyPassword " + DRIVER_DN + " 2", "setMutualAuthKeystorePassword " + DRIVER_DN + " 3",
            "setAppPassword " + DRIVER_DN + " 3", "setDriverObjectPassword " + DRIVER_DN + " 4"), fake.calls);
        assertFalse("the shim password goes through the engine, never as an attribute write", fake.entries.get(DRIVER_DN).attrs.containsKey("DirXML-ShimAuthPassword"));
        fake.calls.clear();
        assertTrue(Operate.secretsRemove(fake, env, DRIVER, "remote-loader", null, false, null, tree).ok);
        assertTrue(Operate.secretsRemove(fake, env, DRIVER, "key", null, false, null, tree).ok);
        assertTrue(Operate.secretsRemove(fake, env, DRIVER, "keystore", null, false, null, tree).ok);
        assertTrue(Operate.secretsRemove(fake, env, DRIVER, "shim-auth", null, false, null, tree).ok);
        assertEquals(List.of("clearRemoteLoaderPassword " + DRIVER_DN, "clearMutualAuthKeyPassword " + DRIVER_DN, "clearMutualAuthKeystorePassword " + DRIVER_DN,
            "clearAppPassword " + DRIVER_DN), fake.calls);
        // a driver object password is replaced, never removed
        Operate.Result noRemove = Operate.secretsRemove(fake, env, DRIVER, "driver-object", null, false, null, tree);
        assertTrue(noRemove.text(), !noRemove.ok && noRemove.text().contains("not removed, only replaced"));
        // a clear-text value an earlier version wrote is reported when it had to be deleted first
        fake.clearTextAppPassword = true;
        Operate.Result healed = Operate.secretsSet(fake, env, DRIVER, "shim-auth", null, secrets, false, false, null, tree);
        assertTrue(healed.text(), healed.ok && healed.text().contains("note: a clear-text DirXML-ShimAuthPassword") && healed.json().contains("\"note\":"));
        Operate.Result bad = Operate.secretsSet(fake, env, DRIVER, "nope", null, secrets, false, false, null, tree);
        assertTrue(bad.text(), !bad.ok && bad.text().contains("--kind is one of"));
        Operate.Result noName = Operate.secretsSet(fake, env, DRIVER, "named", null, secrets, false, false, null, tree);
        assertTrue(noName.text(), !noName.ok && noName.text().contains("--name"));
    }

    @Test
    public void logLevelShowsAndSetsADriverAndTheSet() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry d = FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver"));
        fake.entries.put(DRIVER_DN, d);
        Vault.Entry ds = FakeEngine.entry(DS_DN, "driverset1", List.of("Top", "DirXML-DriverSet"));
        FakeEngine.put(ds, "DirXML-DriverTraceLevel", List.of("1"));
        FakeEngine.put(ds, "DirXML-LogEvents", List.of("3", "4", "5", "35", "38", "39"));
        FakeEngine.put(ds, "DirXML-LogLimit", List.of("50"));
        fake.entries.put(DS_DN, ds);
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        Operate.Result show = Operate.logLevelShow(fake, env, DRIVER);
        assertTrue(show.text(), show.text().contains("uses the driver set's settings"));
        Operate.Result setShow = Operate.logLevelShow(fake, env, null);
        assertTrue(setShow.text(), setShow.text().contains("1 (errors-and-warnings)"));
        assertTrue(setShow.json(), setShow.json().contains("\"events\":[3,4,5,35,38,39]"));
        Path tree = Files.createTempDirectory("op");
        Operate.Result set = Operate.logLevelSet(fake, env, DRIVER, 0, null, 20, null, false, null, tree);
        assertTrue(set.text(), set.ok);
        assertEquals("0", d.string("DirXML-DriverTraceLevel"));
        assertEquals("20", d.string("DirXML-LogLimit"));
        assertTrue(fake.calls.toString(), fake.calls.contains("setLogEvents " + DRIVER_DN + " [4, 5, 38]"));
        Operate.Result off = Operate.logLevelSet(fake, env, DRIVER, 3, null, null, null, false, null, tree);
        assertTrue(off.text(), off.ok);
        assertTrue(fake.calls.toString(), fake.calls.contains("clearLogEvents " + DRIVER_DN));
        Operate.Result specific = Operate.logLevelSet(fake, env, DRIVER, 5, null, null, null, false, null, tree);
        assertTrue(specific.text(), !specific.ok && specific.text().contains("needs --events"));
        Operate.Result inherit = Operate.logLevelSet(fake, env, DRIVER, null, null, null, null, true, false, null, tree);
        assertTrue(inherit.text(), inherit.ok);
        assertTrue(d.string("DirXML-DriverTraceLevel") == null && d.string("DirXML-LogLimit") == null);
        assertEquals(0, Operate.logLevelValue("errors"));
        assertEquals(5, Operate.logLevelValue("specific-events"));
        assertEquals(-1, Operate.logLevelValue("loud"));
    }

    @Test
    public void migrateIntoTheApplicationQueuesOneSyncPerObject() throws Exception {
        FakeEngine fake = new FakeEngine();
        fake.entries.put(DRIVER_DN, FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver")));
        fake.states.put(DRIVER_DN, Vault.STATE_RUNNING);
        fake.searches.put("(employeeType=contractor)", List.of(
            FakeEngine.entry("cn=a,ou=users,o=data", "a", List.of("Top", "User")),
            FakeEngine.entry("cn=b,ou=users,o=data", "b", List.of("Top", "User"))));
        fake.submitAnswer = "<nds><output><status level=\"success\"/></output></nds>";
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        Path tree = Files.createTempDirectory("op");
        Operate.Result dry = Operate.migrateIntoApp(fake, env, DRIVER, "ou=users,o=data", "(employeeType=contractor)", "User", 500, true, false, null, tree);
        assertTrue(dry.text(), dry.ok && dry.text().contains("2 object(s) would be migrated") && fake.submitted.isEmpty() && fake.queued.isEmpty());
        Operate.Result r = Operate.migrateIntoApp(fake, env, DRIVER, "ou=users,o=data", "(employeeType=contractor)", "User", 1, false, true, null, tree);
        assertTrue(r.text(), r.ok);
        // queued into the cache (QueueEvent), never submitted as a command: a submitted <sync> reaches the shim raw
        assertTrue(fake.submitted.toString(), fake.submitted.isEmpty());
        assertEquals(1, fake.queued.size());
        assertTrue(fake.queued.get(0), fake.queued.get(0).contains("<sync class-name=\"User\" event-id=\"dirxmldev-migrate\" src-dn=\"data\\users\\a\"/>"));
        assertTrue(r.text(), r.text().contains("1 object(s) queued into 'Querytest': 1 queued, 0 failed"));
        fake.states.put(DRIVER_DN, Vault.STATE_STOPPED);
        Operate.Result stopped = Operate.migrateIntoApp(fake, env, DRIVER, "ou=users,o=data", "(employeeType=contractor)", "User", 500, false, true, null, tree);
        assertTrue(stopped.text(), !stopped.ok && stopped.text().contains("needs a running driver"));
    }

    @Test
    public void emailServerShowsAndSetsTheCollectionsSmtpSettings() throws Exception {
        FakeEngine fake = new FakeEngine();
        String coll = "cn=Default Notification Collection,cn=Security";
        Vault.Entry c = FakeEngine.entry(coll, "Default Notification Collection", List.of("Top", "notfTemplateCollection"));
        FakeEngine.put(c, "notfSMTPEmailHost", List.of("mail.example.com"));
        fake.entries.put(coll, c);
        fake.searches.put("(objectClass=notfTemplateCollection)", List.of(c));
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        Operate.Result show = Operate.emailServerShow(fake, env);
        assertTrue(show.text(), show.ok && show.text().contains("host      mail.example.com") && show.text().contains("password  -"));
        Path tree = Files.createTempDirectory("op");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("port", "587");
        values.put("from", "idm@example.com");
        values.put("tls", "true");
        Operate.Result set = Operate.emailServerSet(fake, env, values, "pw".toCharArray(), false, null, tree);
        assertTrue(set.text(), set.ok);
        assertEquals("587", c.string("notfSMTPPort"));
        assertEquals("true", c.string("notfSMTPUseTLS"));
        assertEquals("pw", c.string("notfSMTPMailPassword"));
        Operate.Result again = Operate.emailServerShow(fake, env);
        assertTrue(again.text(), again.text().contains("password  (set)") && again.json().contains("\"passwordSet\":true"));
        assertTrue(again.text(), !again.text().contains("pw\n"));
        Operate.Result nothing = Operate.emailServerSet(fake, env, Map.of(), null, false, null, tree);
        assertTrue(nothing.text(), !nothing.ok && nothing.text().contains("nothing to set"));
    }

    // ---- L1: the low set (docs/console-gaps.md §13) ----

    @Test
    public void activationIsShownAndAppliedThroughTheEngine() throws Exception {
        FakeEngine fake = new FakeEngine();
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        Operate.Result none = Operate.driversetActivation(fake, env);
        assertTrue(none.text(), none.ok && none.text().contains("no document reported") && none.text().contains("none on the driver set"));
        Vault.Entry ds = FakeEngine.entry(DS_DN, "driverset1", List.of("Top", "DirXML-DriverSet"));
        FakeEngine.put(ds, "DirXML-Act2", List.of("1797961437#0#x"));
        fake.entries.put(DS_DN, ds);
        Operate.Result attrs = Operate.driversetActivation(fake, env);
        assertTrue(attrs.text(), attrs.text().contains("DirXML-Act2             present (opens with 2026-12-22)"));
        assertTrue(attrs.text(), !attrs.text().contains("1797961437#0#x"));
        fake.activation = "<activation><product>Identity Manager</product><expires>2027-01-01</expires></activation>";
        Operate.Result some = Operate.driversetActivation(fake, env);
        assertTrue(some.text(), some.text().contains("product         Identity Manager") && some.text().contains("expires         2027-01-01"));
        Path tree = Files.createTempDirectory("op");
        Operate.Result empty = Operate.driversetActivationApply(fake, env, new byte[0], "x.xml", true, null, tree);
        assertTrue(empty.text(), !empty.ok);
        Operate.Result applied = Operate.driversetActivationApply(fake, env, "<credential/>".getBytes("UTF-8"), "x.xml", true, null, tree);
        assertTrue(applied.text(), applied.ok);
        assertEquals(List.of("applyActivation " + DS_DN + " 13"), fake.calls);
    }

    @Test
    public void serversListTheSetAndWhatThisConnectionRuns() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry ds = FakeEngine.entry(DS_DN, "driverset1", List.of("Top", "DirXML-DriverSet"));
        FakeEngine.put(ds, "DirXML-ServerList", List.of("cn=s1,o=system", "cn=s2,o=system"));
        fake.entries.put(DS_DN, ds);
        fake.serverDriverSet = DS_DN;
        Operate.Result r = Operate.driversetServers(fake, env("dev", Environments.Tier.DEV));
        assertTrue(r.text(), r.ok && r.text().contains("server          cn=s1,o=system") && r.text().contains("this connection runs " + DS_DN));
        fake.serverDriverSet = "cn=other,o=system";
        assertTrue(Operate.driversetServers(fake, env("dev", Environments.Tier.DEV)).text().contains("not this one"));
    }

    @Test
    public void metricsCountUsersAndAssociationsByState() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry d = FakeEngine.entry(DRIVER_DN, DRIVER, List.of("Top", "DirXML-Driver"));
        fake.childrenOf.put(DS_DN, List.of(d));
        Vault.Entry u1 = FakeEngine.entry("cn=a,o=data", "a", List.of("Top", "User"));
        Vault.Entry u2 = FakeEngine.entry("cn=b,o=data", "b", List.of("Top", "User"));
        fake.searches.put("(objectClass=User)", List.of(u1, u2));
        fake.searches.put("(&(objectClass=User)(DirXML-Associations=*))", List.of(u1));
        fake.searches.put("(&(objectClass=User)(DirXML-Associations=*)(!(loginDisabled=true)))", List.of(u1));
        fake.searches.put("(DirXML-Associations=" + DRIVER_DN + "#1#*)", List.of(u1));
        Operate.Result r = Operate.engineMetrics(fake, env("dev", Environments.Tier.DEV), null);
        assertTrue(r.text(), r.ok && r.text().startsWith("users 2 · with an association 1 · of those enabled 1"));
        assertTrue(r.json(), r.json().contains("\"processed\":1") && r.json().contains("\"pending\":0"));
    }

    @Test
    public void rightsDecodeTheBitsPerAttribute() throws Exception {
        FakeEngine fake = new FakeEngine();
        String obj = "ou=users,o=data";
        fake.privileges.put(obj + "|" + DRIVER_DN + "|[Entry Rights]", 1 + 2 + 4 + 8);
        fake.privileges.put(obj + "|" + DRIVER_DN + "|[All Attributes Rights]", 1 + 2 + 4);
        fake.privileges.put(obj + "|" + DRIVER_DN + "|Surname", 32);
        Operate.Result r = Operate.driverRights(fake, env("dev", Environments.Tier.DEV), DRIVER, obj, List.of("Surname", "Password"));
        assertTrue(r.text(), r.text().contains("[Entry Rights]            browse add delete rename"));
        assertTrue(r.text(), r.text().contains("[All Attributes Rights]   compare read write"));
        assertTrue(r.text(), r.text().contains("Surname                   supervisor"));
        assertTrue(r.text(), r.text().contains("Password                  ? ("));
        assertEquals(List.of("compare", "read", "write", "self", "supervisor", "inheritance-control"), Operate.rightsNames(1 + 2 + 4 + 8 + 32 + 64, false));
        assertTrue(!Operate.driverRights(fake, env("dev", Environments.Tier.DEV), DRIVER, null, List.of()).ok);
    }

    @Test
    public void workOrdersAreListedNewestDueFirst() throws Exception {
        FakeEngine fake = new FakeEngine();
        Vault.Entry w1 = FakeEngine.entry("cn=wo1,cn=WorkOrders," + DS_DN, "wo1", List.of("Top", "DirXML-WorkOrder"));
        FakeEngine.put(w1, "DirXML-nwoStatus", List.of("pending"));
        FakeEngine.put(w1, "DirXML-DueDate", List.of("20261001000000Z"));
        Vault.Entry w2 = FakeEngine.entry("cn=wo2,cn=WorkOrders," + DS_DN, "wo2", List.of("Top", "DirXML-WorkOrder"));
        FakeEngine.put(w2, "DirXML-nwoStatus", List.of("configured"));
        FakeEngine.put(w2, "DirXML-DueDate", List.of("20261101000000Z"));
        FakeEngine.put(w2, "Description", List.of("new hire"));
        fake.searches.put("(objectClass=DirXML-WorkOrder)", List.of(w1, w2));
        Operate.Result r = Operate.workOrders(fake, env("dev", Environments.Tier.DEV), null, 200);
        assertTrue(r.text(), r.ok && r.text().startsWith("2 work order(s) under " + DS_DN));
        assertTrue(r.text(), r.text().indexOf("wo2") < r.text().indexOf("wo1"));
        assertTrue(r.text(), r.text().contains("new hire"));
    }

    // ---- G14 work orders, G8 templates read live -------------------------------------------------

    private static final String WO_DRIVER = "cn=Work Orders," + DS_DN;
    private static final String WO_CONTAINER = "ou=WorkOrders,o=data";

    /** A Work Order driver whose container GCV is in slash form, and the levels it resolves through. */
    private static FakeEngine workOrderVault(String gcv) {
        FakeEngine fake = new FakeEngine();
        Vault.Entry drv = FakeEngine.entry(WO_DRIVER, "Work Orders", List.of("Top", "DirXML-Driver"));
        FakeEngine.put(drv, "DirXML-JavaModule", List.of(Operate.WORK_ORDER_SHIM));
        if (gcv != null) {
            FakeEngine.put(drv, "DirXML-ConfigValues", List.of("<configuration-values><definitions><definition dn-space=\"dirxml\" dn-type=\"slash\" name=\"idv.workorder.container\" type=\"dn\"><value>" + gcv + "</value></definition></definitions></configuration-values>"));
        }
        fake.entries.put(WO_DRIVER, drv);
        fake.entries.put(DS_DN, FakeEngine.entry(DS_DN, "driverset1", List.of("Top", "DirXML-DriverSet")));
        fake.searches.put("(objectClass=DirXML-Driver)", List.of(drv));
        Vault.Entry data = FakeEngine.entry("o=data", null, List.of("Top", "Organization"));
        Vault.Entry wo = FakeEngine.entry(WO_CONTAINER, null, List.of("Top", "organizationalUnit"));
        fake.entries.put(WO_CONTAINER, wo);
        fake.searches.put("(|(o=data)(ou=data)(cn=data)(dc=data)(c=data)(l=data))", List.of(data));
        fake.searches.put("(|(o=WorkOrders)(ou=WorkOrders)(cn=WorkOrders)(dc=WorkOrders)(c=WorkOrders)(l=WorkOrders))", List.of(wo));
        return fake;
    }

    @Test
    public void theWorkOrderContainerComesFromTheGcvInSlashForm() throws Exception {
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        assertEquals(List.of(WO_CONTAINER), Operate.workOrderContainers(workOrderVault("data\\WorkOrders"), env));
        assertEquals("a leading tree name is skipped", List.of(WO_CONTAINER), Operate.workOrderContainers(workOrderVault("\\TREE\\data\\WorkOrders"), env));
        assertEquals("an LDAP DN that is there", List.of(WO_CONTAINER), Operate.workOrderContainers(workOrderVault(WO_CONTAINER), env));
        assertEquals("an LDAP DN that is not: the driver itself", List.of(WO_DRIVER), Operate.workOrderContainers(workOrderVault("ou=x,o=data"), env));
        assertEquals("no GCV: the driver itself, NetIQ's suggested container", List.of(WO_DRIVER), Operate.workOrderContainers(workOrderVault(null), env));
        assertEquals("no Work Order driver", List.of(), Operate.workOrderContainers(new FakeEngine(), env));

        // NOVLWOBASE installs the GCV in a GCV object linked to the driver (policy set 14), not in the driver's own values
        FakeEngine linked = workOrderVault(null);
        String gcvs = "cn=NOVLWOBASE-GCVs," + WO_DRIVER;
        Vault.Entry g = FakeEngine.entry(gcvs, "NOVLWOBASE-GCVs", List.of("Top", "DirXML-GlobalConfigDef"));
        FakeEngine.put(g, "DirXML-ConfigValues", List.of("<configuration-values><definitions><definition name=\"idv.workorder.container\" type=\"dn\">"
            + "<value>data\\WorkOrders</value></definition></definitions></configuration-values>"));
        linked.entries.put(gcvs, g);
        FakeEngine.put(linked.entries.get(WO_DRIVER), "DirXML-Policies", List.of(gcvs + "#0#14"));
        assertEquals("from the linked GCV object", List.of(WO_CONTAINER), Operate.workOrderContainers(linked, env));

        // the same GCV object with the value in DirXML-Data instead
        g.attrs.remove("DirXML-ConfigValues");
        FakeEngine.put(g, "DirXML-Data", List.of("<configuration-values><definitions><definition name=\"idv.workorder.container\" type=\"dn\">"
            + "<value>data\\WorkOrders</value></definition></definitions></configuration-values>"));
        assertEquals("from the linked GCV object's DirXML-Data", List.of(WO_CONTAINER), Operate.workOrderContainers(linked, env));
    }

    @Test
    public void aReadOnlyEngineLooksUpWorkOrderDriversThroughTheCallersOwnReads() throws Exception {
        FakeEngine source = workOrderVault("data\\WorkOrders");
        Operate.Engine reader = Operate.readOnly(new Operate.Directory() {
            public Vault.Entry read(String dn) {
                return source.read(dn);
            }

            public List<Vault.Entry> search(String base, String filter, int scope) {
                return source.search(base, filter, scope);
            }
        });
        assertEquals(WO_CONTAINER, Operate.workOrderDrivers(reader, DS_DN).get(0).container());
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> reader.startDriver(WO_DRIVER));
        assertTrue(e.getMessage(), e.getMessage().contains("needs an engine connection"));
    }

    @Test
    public void eachWorkOrderDriverSaysWhereItsContainerCameFrom() throws Exception {
        Operate.WorkOrderDriver resolved = Operate.workOrderDrivers(workOrderVault("data\\WorkOrders"), DS_DN).get(0);
        assertEquals(WO_DRIVER, resolved.driver().dn);
        assertEquals("data\\WorkOrders", resolved.gcv());
        assertEquals(WO_CONTAINER, resolved.container());
        assertEquals("gcv", resolved.from());
        Operate.WorkOrderDriver unresolved = Operate.workOrderDrivers(workOrderVault("data\\Missing"), DS_DN).get(0);
        assertEquals(List.of("data\\Missing", WO_DRIVER, "gcv-unresolved"), List.of(unresolved.gcv(), unresolved.container(), unresolved.from()));
        Operate.WorkOrderDriver none = Operate.workOrderDrivers(workOrderVault(null), DS_DN).get(0);
        assertEquals(java.util.Arrays.asList(null, WO_DRIVER, "driver"), java.util.Arrays.asList(none.gcv(), none.container(), none.from()));

        // the GCV on the driver set when the driver has none
        FakeEngine fromSet = workOrderVault(null);
        FakeEngine.put(fromSet.entries.get(DS_DN), "DirXML-ConfigValues", List.of("<configuration-values><definitions><definition name=\"idv.workorder.container\" type=\"dn\">"
            + "<value>data\\WorkOrders</value></definition></definitions></configuration-values>"));
        assertEquals(WO_CONTAINER, Operate.workOrderDrivers(fromSet, DS_DN).get(0).container());

        // a Work Order driver behind a Remote Loader runs the Remote Loader's shim, but has the workorder-dn shim parameter
        FakeEngine remote = workOrderVault("data\\WorkOrders");
        Vault.Entry drv = remote.entries.get(WO_DRIVER);
        drv.attrs.remove("DirXML-JavaModule");
        FakeEngine.put(drv, "DirXML-JavaModule", List.of("com.novell.nds.dirxml.remote.driver.DriverShimImpl"));
        assertEquals("another driver is not a Work Order driver", List.of(), Operate.workOrderDrivers(remote, DS_DN));
        FakeEngine.put(drv, "DirXML-ShimConfigInfo", List.of("<driver-config><driver-options/><subscriber-options/><publisher-options>"
            + "<workorder-dn display-name=\"Work order container\">data\\WorkOrders</workorder-dn></publisher-options></driver-config>"));
        assertEquals(WO_CONTAINER, Operate.workOrderDrivers(remote, DS_DN).get(0).container());
    }

    @Test
    public void aWorkOrderIsCreatedChangedAndDeleted() throws Exception {
        Path tree = Files.createTempDirectory("wo-tree");
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        FakeEngine fake = workOrderVault("data\\WorkOrders");
        Map<String, String> fields = new LinkedHashMap<>(Map.of("due", "2026-12-31T23:59:00Z", "description", "new hire", "content", "<add-user/>"));
        Operate.Result made = Operate.workOrderCreate(fake, env, null, "wo1", fields, null, true, null, tree);
        assertTrue(made.text(), made.ok);
        Vault.Entry wo = fake.entries.get("cn=wo1," + WO_CONTAINER);
        assertEquals("pending, as a new one is", "pending", wo.string("DirXML-nwoStatus"));
        assertEquals("no repeat unless given", "0", wo.string("DirXML-nwoRepeatInterval"));
        assertEquals("20261231235900Z", wo.string("DirXML-DueDate"));
        assertNull(wo.string("DirXML-nwoDoItNowFlag"));
        assertEquals("<add-user/>", wo.string("DirXML-nwoContent"));
        assertTrue(wo.hasClass("DirXML-WorkOrder"));
        assertFalse("not twice", Operate.workOrderCreate(fake, env, null, "wo1", fields, null, true, null, tree).ok);

        assertFalse(Operate.workOrderCreate(fake, env, null, "bad", Map.of("status", "configured"), null, true, null, tree).ok);
        assertFalse(Operate.workOrderCreate(fake, env, null, "bad", Map.of("repeat-minutes", "-5"), null, true, null, tree).ok);
        assertFalse(Operate.workOrderCreate(fake, env, null, "bad", Map.of("due", "next tuesday"), null, true, null, tree).ok);
        assertFalse(Operate.workOrderCreate(fake, env, null, "bad", Map.of(), List.of("cn=nope," + WO_CONTAINER), true, null, tree).ok);

        // do it now: the flag, and no due date; a dependent; a cleared description
        Operate.Result set = Operate.workOrderSet(fake, env, "cn=wo1," + WO_CONTAINER,
            new LinkedHashMap<>(Map.of("due", "now", "description", "", "status", "onhold", "repeat-minutes", "1440")), List.of(WO_CONTAINER), true, null, tree);
        assertTrue(set.text(), set.ok);
        assertNull(wo.string("DirXML-DueDate"));
        assertEquals("TRUE", wo.string("DirXML-nwoDoItNowFlag"));
        assertNull(wo.string("description"));
        assertEquals("onhold", wo.string("DirXML-nwoStatus"));
        assertEquals("1440", wo.string("DirXML-nwoRepeatInterval"));
        assertEquals(List.of(WO_CONTAINER), wo.strings("DirXML-nwoDependentWorkOrder"));

        fake.searches.put("(objectClass=DirXML-WorkOrder)", List.of(wo));
        Operate.Result list = Operate.workOrders(fake, env, null, 200);
        assertTrue(list.text(), list.text().startsWith("1 work order(s) under " + WO_CONTAINER));
        assertTrue(list.json(), list.json().contains("\"now\":true") && list.json().contains("\"status\":\"onhold\""));
        assertTrue(Operate.workOrderShow(fake, env, "cn=wo1," + WO_CONTAINER).text().contains("1440"));
        assertFalse(Operate.workOrderShow(fake, env, WO_DRIVER).ok);

        assertTrue(Operate.workOrderDelete(fake, env, "cn=wo1," + WO_CONTAINER, true, null, tree).ok);
        assertEquals(List.of("cn=wo1," + WO_CONTAINER), fake.deletedDns);
        String log = Files.readString(DeployLog.file(tree, "dev"));
        assertTrue(log, log.contains("workorder.create") && log.contains("workorder.set") && log.contains("workorder.delete"));
    }

    @Test
    public void templatesAreListedAndShownAsTheVaultHoldsThem() throws Exception {
        FakeEngine fake = new FakeEngine();
        String coll = "cn=Default Notification Collection,cn=Security";
        Vault.Entry c = FakeEngine.entry(coll, "Default Notification Collection", List.of("Top", "notfTemplateCollection"));
        fake.searches.put("(objectClass=notfTemplateCollection)", List.of(c));
        Vault.Entry t = FakeEngine.entry("cn=Welcome," + coll, "Welcome", List.of("Top", "notfMergeTemplate"));
        FakeEngine.put(t, "notfMergeTemplateSubject", List.of("Hello $FirstName$"));
        FakeEngine.put(t, "notfMergeTemplateData", List.of("<html xmlns:form=\"http://www.novell.com/dirxml/workflow/form\"><form:token-descriptions/><body><p>Dear <b>$FirstName$</b>,<br/>see $URL$</p></body></html>"));
        FakeEngine.put(t, "DirXML-pkgGUID", List.of("ABC"));
        Vault.Entry broken = FakeEngine.entry("cn=Broken," + coll, "Broken", List.of("Top", "notfMergeTemplate"));
        FakeEngine.put(broken, "notfMergeTemplateData", List.of("<p>not closed"));
        fake.entries.put(t.dn, t);
        fake.entries.put(broken.dn, broken);
        fake.searches.put("(objectClass=notfMergeTemplate)", List.of(t, broken));
        Environments.Environment env = env("dev", Environments.Tier.DEV);
        Operate.Result list = Operate.templateList(fake, env);
        assertTrue(list.text(), list.ok && list.text().startsWith("2 template(s)"));
        assertTrue(list.json(), list.json().contains("\"packaged\":true"));
        Operate.Result show = Operate.templateShow(fake, env, "Welcome");
        assertTrue(show.json(), show.json().contains("\"tokens\":[\"FirstName\",\"URL\"]") && show.json().contains("\"readable\":true"));
        assertTrue(Operate.templateShow(fake, env, "Broken").json().contains("\"readable\":false"));
        assertFalse(Operate.templateShow(fake, env, "Nope").ok);
    }

}
