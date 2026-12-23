package com.akbank.analytics.applications.bo.universecontext;

import com.akbank.analytics.applications.bo.app.RunLog;
import com.akbank.analytics.applications.bo.common.BoLogon;
import com.akbank.analytics.applications.bo.config.AppConfig;
import com.akbank.analytics.applications.bo.credential.SboxCredentialProvider;
import com.akbank.analytics.applications.bo.model.BoEnvironment;
import com.akbank.analytics.applications.bo.model.Credential;
import com.akbank.analytics.applications.bo.sdk.BoSession;
import com.akbank.analytics.applications.bo.universesecurity.UniverseRef;
import com.akbank.analytics.applications.bo.universesecurity.UniverseTree;
import com.crystaldecisions.sdk.occa.infostore.IInfoObject;
import com.crystaldecisions.sdk.occa.infostore.IInfoStore;
import com.sap.sl.sdk.authoring.businesslayer.BusinessLayer;
import com.sap.sl.sdk.authoring.businesslayer.RelationalBusinessLayer;
import com.sap.sl.sdk.authoring.cms.CmsResourceService;
import com.sap.sl.sdk.authoring.datafoundation.Context;
import com.sap.sl.sdk.authoring.datafoundation.DataFoundation;
import com.sap.sl.sdk.authoring.datafoundation.SQLJoin;
import com.sap.sl.sdk.authoring.local.LocalResourceService;
import com.sap.sl.sdk.framework.SlContext;
import com.sap.sl.sdk.framework.cms.CmsSessionService;

import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * UNX universe'lerin data foundation context'lerini ve her context'teki join'leri Excel'de açılan CSV'ye döker.
 * SADECE OKUR: universe retrieve edilip yerelde açılır, hiçbir şey kaydedilmez / yayınlanmaz; yerel kopya silinir.
 *
 * Kullanım:
 *   UniverseContextApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--universe metin] [--joins]
 *
 *   --folder   : sadece bu klasör ve altındaki universe'ler. Önce kökten aranır (AKBANK = /Universes/AKBANK);
 *                bulunamazsa klasör adı / yol parçası ağacın herhangi bir yerinde aranır (UNX_ODS -> /Universes/AKBANK/UNX_ODS)
 *   --universe : sadece adında bu metin geçen universe'ler (büyük/küçük harf duyarsız)
 *   --joins    : her context'teki join'leri de yaz (yoksa her context tek satır: ContextRows.HEADER)
 *
 * --joins ile her context için: INCLUDED ve EXCLUDED join'ler (Context.getIncludedJoins / getExcludedJoins) ve
 * context'te hiç listelenmeyen join'ler NEUTRAL (DataFoundation.getJoins() - included - excluded).
 * Çıktı kolonları UNV dökümüyle (unv-csharp "contexts") aynıdır: bkz. ContextRows.HEADER / HEADER_JOINS.
 *
 * Çıkış kodu: 0 = başarılı, 1 = bazı universe'ler okunamadı, 2 = hata.
 */
public final class UniverseContextApp {

    private static final String USAGE =
            "Kullanım: UniverseContextApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--universe metin] [--joins]";

    public static void main(String[] args) {
        int exitCode;
        RunLog log = null;
        try {
            Path base = Paths.get(System.getProperty("user.dir"));
            log = RunLog.open(base.resolve("logs"), "universe_context");
            exitCode = run(args, base, log);
        } catch (Throwable t) {
            if (log != null) log.error("Beklenmeyen hata, uygulama durduruldu", t);
            else t.printStackTrace();
            exitCode = 2;
        } finally {
            if (log != null) log.close();
        }
        System.exit(exitCode);   // BO SDK'nın arka plan thread'leri JVM'i açık tutmasın
    }

    /** Dökülecek universe. */
    static final class Target {
        final int id;
        final String path, cuid;
        /** retrieveUniverse'e verilen yol: CMS adları kırpılmadan (bkz. UniverseTree.cmsPathOf). */
        final String cmsPath;

        Target(int id, String path, String cuid, String cmsPath) {
            this.id = id;
            this.path = path;
            this.cuid = cuid;
            this.cmsPath = cmsPath;
        }
    }

    private static int run(String[] args, Path base, RunLog log) throws Exception {
        List<String> positional = new ArrayList<>();
        String envArg = null, folderArg = null, nameFilter = null;
        boolean joins = false;
        for (int i = 0; i < args.length; i++) {
            if ("--env".equalsIgnoreCase(args[i]) && i + 1 < args.length) envArg = args[++i];
            else if ("--folder".equalsIgnoreCase(args[i]) && i + 1 < args.length) folderArg = args[++i];
            else if ("--universe".equalsIgnoreCase(args[i]) && i + 1 < args.length) nameFilter = args[++i].trim();
            else if ("--joins".equalsIgnoreCase(args[i])) joins = true;
            else positional.add(args[i]);
        }
        if (positional.size() != 1) {
            log.error(USAGE);
            log.error("1 parametre (credentials.json) bekleniyordu, " + positional.size() + " geldi. Gelenler:");
            for (int i = 0; i < positional.size(); i++) log.error("  [" + (i + 1) + "] " + positional.get(i));
            return 2;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());

        log.info("Başladı (sadece okuma, universe'ler kaydedilmez / yayınlanmaz).");
        log.info("Kapsam: " + (UniverseRef.folderSegments(folderArg) == null ? "tüm Universes ağacı"
                        : "klasör '" + String.join("/", UniverseRef.folderSegments(folderArg)) + "' ve altı")
                + (nameFilter == null ? "" : ", adında '" + nameFilter + "' geçenler")
                + (joins ? ", join'ler dahil" : ", context başına tek satır"));
        log.info("Log: " + log.getPath());

        AppConfig config = AppConfig.load(Paths.get(positional.get(0)));
        BoEnvironment env = BoLogon.pickEnvironment(config, envArg);
        if (env == null) {
            log.error("Ortam seçilemedi. credentials.json'daki ortamlar: " + BoLogon.cmsList(config) + ". --env ile belirtin.");
            return 2;
        }
        SboxCredentialProvider sbox = new SboxCredentialProvider(
                config.getSboxEndpoint(), config.getSboxUsername(), config.getSboxPassword());
        String cms = env.getCms();
        Credential boCredential = sbox.get(env.getSbox());
        Path csv = base.resolve("reports").resolve("universe_context_unx_" + stamp + ".csv");
        Path workDir = base.resolve("retrieve");

        try (BoSession session = BoLogon.logonWithRetry(cms, boCredential, log)) {
            IInfoStore store = session.getInfoStore();
            log.info("[" + cms + "] Bağlanıldı.");

            boolean[] anywhere = new boolean[1];
            List<Target> targets = listUnx(store, folderArg, nameFilter, anywhere);
            if (anywhere[0] && !targets.isEmpty()) {
                java.util.Set<String> folders = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                for (Target t : targets) folders.add(t.path.substring(0, t.path.lastIndexOf('/')));
                log.info("Klasör kökten bulunamadı, ağacın her yerinde arandı. Eşleşen klasörler (" + folders.size() + "):");
                int shown = 0;
                for (String f : folders) {
                    if (++shown > 20) { log.info("  ... (+" + (folders.size() - 20) + ")"); break; }
                    log.info("  " + f);
                }
            }
            log.info("Kapsamdaki UNX universe: " + targets.size());
            if (targets.isEmpty()) {
                log.error("Kapsamda UNX universe yok. --folder / --universe değerini kontrol edin "
                        + "ya da kullanıcının universe görme yetkisi olmayabilir.");
                return 2;
            }

            int ok = 0, failed = 0, contexts = 0;
            List<String> lines = new ArrayList<>();
            SlContext sl = SlContext.create();
            try {
                sl.getService(CmsSessionService.class).setSession(session.getEnterpriseSession());
                CmsResourceService cmsService = sl.getService(CmsResourceService.class);
                LocalResourceService local = sl.getService(LocalResourceService.class);
                Files.createDirectories(workDir);

                for (int i = 0; i < targets.size(); i++) {
                    Target t = targets.get(i);
                    String label = "[" + (i + 1) + "/" + targets.size() + "] " + t.path;
                    try {
                        int before = lines.size();
                        int c = readUniverse(cmsService, local, workDir, t, lines, joins);
                        contexts += c;
                        ok++;
                        log.info(label + " OK (" + c + " context, " + (lines.size() - before) + " satır)");
                    } catch (Exception ex) {
                        failed++;
                        lines.add(noteLine(t, null, null, "OKUNAMADI: " + RunLog.describe(ex), joins));
                        log.error(label + " okunamadı", ex);
                    }
                }
            } finally {
                try { sl.close(); } catch (Exception e) { log.warn("SlContext kapatılamadı: " + e); }
            }

            write(csv, joins ? ContextRows.HEADER_JOINS : ContextRows.HEADER, lines);
            log.info("Bitti. Universe: " + ok + " okundu, " + failed + " okunamadı; context: " + contexts
                    + "; satır: " + lines.size());
            log.info("Rapor: " + csv);
            if (ok == 0) return 2;
            return failed == 0 ? 0 : 1;
        }
    }

    /** Universe'ü indirir, data foundation'daki context'leri satırlara çevirir, kapatır ve yerel kopyayı siler. */
    private static int readUniverse(CmsResourceService cmsService, LocalResourceService local, Path workDir,
                                    Target t, List<String> out, boolean joins) throws Exception {
        Path dir = Files.createTempDirectory(workDir, "ctx_");
        BusinessLayer bl = null;
        DataFoundation df = null;
        String step = "indirme (retrieveUniverse \"" + t.cmsPath + "\")";
        try {
            String blxPath = cmsService.retrieveUniverse(t.cmsPath, dir.toString(), true);
            step = "business layer açma (" + blxPath + ")";
            bl = (BusinessLayer) local.load(blxPath);
            if (!(bl instanceof RelationalBusinessLayer)) {
                out.add(noteLine(t, null, null, "ilişkisel değil (data foundation yok): " + bl.getClass().getSimpleName(), joins));
                return 0;
            }
            String dfPath = ((RelationalBusinessLayer) bl).getDataFoundationPath();
            step = "data foundation açma (" + dfPath + ")";
            df = (DataFoundation) local.load(dfPath);
            step = joins ? "context / join okuma" : "context okuma";

            List<?> ctxs = df.getContexts();
            if (ctxs == null || ctxs.isEmpty()) {
                out.add(noteLine(t, null, null, "context yok (" + df.getJoins().size() + " join)", joins));
                return 0;
            }
            List<Object> allJoins = joins ? new ArrayList<Object>(df.getJoins()) : null;
            for (Object o : ctxs) {
                Context ctx = (Context) o;
                String name = stringProperty(ctx, "getName");
                String desc = stringProperty(ctx, "getDescription");
                if (!joins) {
                    out.add(ContextRows.contextLine("UNX", t.path, t.cuid, name, desc, null));
                    continue;
                }
                Map<Object, Boolean> listed = new IdentityHashMap<>();
                int before = out.size();

                for (Object j : ctx.getIncludedJoins()) {
                    listed.put(j, Boolean.TRUE);
                    out.add(joinLine(t, name, desc, ContextRows.INCLUDED, j));
                }
                for (Object j : ctx.getExcludedJoins()) {
                    listed.put(j, Boolean.TRUE);
                    out.add(joinLine(t, name, desc, ContextRows.EXCLUDED, j));
                }
                for (Object j : allJoins) {
                    if (!listed.containsKey(j)) out.add(joinLine(t, name, desc, ContextRows.NEUTRAL, j));
                }
                if (out.size() == before) {
                    out.add(ContextRows.line("UNX", t.path, t.cuid, name, desc, null, null, null, "join yok"));
                }
            }
            return ctxs.size();
        } catch (Exception e) {
            throw new Exception(step + " adımında hata: " + e, e);
        } finally {
            if (df != null) {
                try { local.close(df); } catch (Exception e) { System.err.println("Data foundation kapatılamadı: " + t.path + " - " + e); }
            }
            if (bl != null) {
                try { local.close(bl); } catch (Exception e) { System.err.println("Business layer kapatılamadı: " + t.path + " - " + e); }
            }
            deleteQuietly(dir);
        }
    }

    /** Join'siz açıklama satırı (context yok, okunamadı ...), seçili çıktı biçiminde. */
    private static String noteLine(Target t, String ctx, String desc, String note, boolean joins) {
        return joins ? ContextRows.line("UNX", t.path, t.cuid, ctx, desc, null, null, null, note)
                     : ContextRows.contextLine("UNX", t.path, t.cuid, ctx, desc, note);
    }

    private static String joinLine(Target t, String ctx, String desc, String state, Object join) {
        if (join instanceof SQLJoin) {
            SQLJoin j = (SQLJoin) join;
            return ContextRows.line("UNX", t.path, t.cuid, ctx, desc, state, j.getExpression(),
                    ContextRows.cardinality(j.getCardinality()), null);
        }
        return ContextRows.line("UNX", t.path, t.cuid, ctx, desc, state, null, null,
                "SQL olmayan join: " + (join == null ? "null" : join.getClass().getSimpleName()));
    }

    /** SDK sürümünde olmayabilecek metinsel özellikler (ör. açıklama): yoksa null, derleme hatası vermez. */
    static String stringProperty(Object o, String getter) {
        try {
            Method m = o.getClass().getMethod(getter);
            Object v = m.invoke(o);
            return v == null ? null : String.valueOf(v);
        } catch (Exception e) {
            return null;
        }
    }

    /** CMS'teki UNX'ler (köke bağlı olanlar), kapsam filtresiyle, yola göre sıralı. */
    static List<Target> listUnx(IInfoStore store, String folderText, String nameFilter, boolean[] anywhereUsed) throws Exception {
        UniverseTree tree = new UniverseTree();
        for (Object x : store.query("SELECT TOP 200000 SI_ID, SI_NAME, SI_PARENTID FROM CI_APPOBJECTS WHERE SI_KIND='Folder'")) {
            IInfoObject o = (IInfoObject) x;
            tree.addFolder(o.getID(), o.getParentID(), o.getTitle());
        }
        for (Object x : store.query("SELECT TOP 200000 SI_ID, SI_NAME, SI_PARENTID, SI_CUID FROM CI_APPOBJECTS WHERE SI_KIND='DSL.Universe'")) {
            IInfoObject o = (IInfoObject) x;
            tree.addUniverse(o.getID(), o.getParentID(), o.getTitle(), o.getCUID(), false);
        }
        return select(tree, folderText, nameFilter, anywhereUsed);
    }

    static List<Target> select(UniverseTree tree, String folderText, String nameFilter) {
        return select(tree, folderText, nameFilter, null);
    }

    /** Önce klasör kökten; hiç universe çıkmazsa ağacın herhangi bir yerinde (anywhereUsed[0] = true). */
    static List<Target> select(UniverseTree tree, String folderText, String nameFilter, boolean[] anywhereUsed) {
        List<String> segs = UniverseRef.folderSegments(folderText);
        List<Target> r = collect(tree, segs, false, nameFilter);
        if (r.isEmpty() && segs != null) {
            r = collect(tree, segs, true, nameFilter);
            if (anywhereUsed != null) anywhereUsed[0] = true;
        }
        Collections.sort(r, new Comparator<Target>() {
            @Override
            public int compare(Target a, Target b) {
                return a.path.compareToIgnoreCase(b.path);
            }
        });
        return r;
    }

    private static List<Target> collect(UniverseTree tree, List<String> segs, boolean anywhere, String nameFilter) {
        List<Target> r = new ArrayList<>();
        String n = nameFilter == null || nameFilter.isEmpty() ? null : nameFilter.toLowerCase(new Locale("tr", "TR"));
        for (UniverseTree.Node node : tree.all()) {
            if (!node.universe || node.unv) continue;
            String path = tree.pathOf(node.id);
            if (path == null) continue;
            if (!UniverseRef.inFolder(path, segs, anywhere)) continue;
            if (n != null && !node.name.toLowerCase(new Locale("tr", "TR")).contains(n)) continue;
            String cmsPath = tree.cmsPathOf(node.id);
            r.add(new Target(node.id, path, node.cuid, cmsPath != null ? cmsPath : path));
        }
        return r;
    }

    /** Excel'de doğrudan açılsın diye UTF-8 BOM + ';' ayraç. */
    private static void write(Path file, String header, List<String> lines) throws IOException {
        Files.createDirectories(file.getParent());
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(header + "\r\n");
            for (String l : lines) w.write(l + "\r\n");
        }
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            System.err.println("Geçici klasör silinemedi: " + dir + " - " + e);
        }
    }
}
