package fr.tbsa.serveur;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.VideoView;
import android.media.MediaPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mode « IPTV seul » : l'application parle directement à votre fournisseur Xtream,
 * sans le PC. TV en direct, Films et Séries IPTV, favoris, reprise de lecture.
 */
public class IptvActivity extends Activity {
    static final int BG = 0xFF08050D, PANEL = 0xFF1A1226, ACC = 0xFF9333EA, TXT = 0xFFECE8F4, DIM = 0xFF9A90AC;

    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(6);
    private FrameLayout root;
    private LinearLayout page;
    private final ArrayList<Runnable> stack = new ArrayList<Runnable>();
    private Runnable current;
    private int gen = 0;
    private final HashMap<String, ArrayList<Row>> cache = new HashMap<String, ArrayList<Row>>();
    private final LruCache<String, Bitmap> imgs = new LruCache<String, Bitmap>(300);

    // liste courante
    private ListView lv;
    private RowAdapter ad;
    private TextView msg;
    private EditText searchBox;
    private Button sortBtn;
    private ArrayList<Row> all = new ArrayList<Row>();
    private int sortMode = 0; // 0 = A-Z, 1 = récents, 2 = note
    private boolean sortable = false;

    // lecteur
    private FrameLayout playerBox;
    private VideoView vv;
    private TextView pTitle, pTime, pErr;
    private ProgressBar pBar, pSpin;
    private boolean playerOn = false, curLive = false;
    private String curAlt = null, curKey = null;
    private ArrayList<Row> playList = new ArrayList<Row>();
    private int playIdx = 0;
    private long barUntil = 0, lastSave = 0;
    private int resumeMs = 0;

    /* ---------- modèle ---------- */

    static class Row {
        String kind = "", id = "", title = "", sub = "", logo = "", ext = "", key = "";
        long added = 0;
        double rating = 0;
        boolean fav = false;
        Object tag = null;
    }

    static class Img extends ImageView {
        String url = "";
        Img(android.content.Context c) { super(c); }
    }

    /* ---------- cycle de vie ---------- */

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("tbsa", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(32), dp(20), dp(32), dp(16));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        buildPlayer();
        setContentView(root);
        if (host().isEmpty() || user().isEmpty()) {
            current = new Runnable() { public void run() { showSetup(); } };
            showSetup();
        } else {
            current = new Runnable() { public void run() { showHome(); } };
            showHome();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (playerOn) { saveNow(); vv.pause(); }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (playerOn && !curLive) vv.start();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    /* ---------- outils ---------- */

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private String host() { return prefs.getString("xt_host", ""); }
    private String user() { return prefs.getString("xt_user", ""); }
    private String pass() { return prefs.getString("xt_pass", ""); }

    private TextView text(String t, int sp, int color) {
        TextView x = new TextView(this);
        x.setText(t);
        x.setTextSize(sp);
        x.setTextColor(color);
        return x;
    }

    private GradientDrawable rect(int c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(c);
        g.setCornerRadius(dp(8));
        return g;
    }

    private StateListDrawable focusBg() {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rect(ACC));
        s.addState(new int[]{android.R.attr.state_pressed}, rect(ACC));
        s.addState(new int[]{}, rect(PANEL));
        return s;
    }

    private Button button(String t, final Runnable r) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setTextColor(TXT);
        b.setBackground(focusBg());
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setFocusable(true);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { r.run(); }
        });
        return b;
    }

    private void addTo(LinearLayout p, View v, int w, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        p.addView(v, lp);
    }

    private String norm(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return n.toLowerCase(Locale.ROOT);
    }

    private String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private String fmt(int ms) {
        int s = Math.max(0, ms / 1000);
        int h = s / 3600, m = (s % 3600) / 60, c = s % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, c) : String.format(Locale.ROOT, "%d:%02d", m, c);
    }

    private String http(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            in.close();
            return o.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private byte[] httpBytes(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            in.close();
            return o.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private String api(String action, String extra) throws Exception {
        return http(host() + "/player_api.php?username=" + enc(user()) + "&password=" + enc(pass())
                + (action.isEmpty() ? "" : "&action=" + action) + extra);
    }

    private JSONArray arr(String t) {
        try {
            t = t.trim();
            if (t.startsWith("[")) return new JSONArray(t);
        } catch (Exception ignored) { }
        return new JSONArray();
    }

    private interface Job { Object run() throws Exception; }
    private interface Done { void ok(Object r); }

    /** Exécute un travail réseau ; ignore le résultat si l'écran a changé entre-temps. */
    private void async(final String wait, final Job j, final Done d) {
        final int g = gen;
        if (msg != null) { msg.setText(wait); msg.setVisibility(View.VISIBLE); }
        io.execute(new Runnable() {
            public void run() {
                Object r = null;
                String err = null;
                try { r = j.run(); } catch (Exception e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
                final Object fr = r;
                final String fe = err;
                ui.post(new Runnable() {
                    public void run() {
                        if (g != gen) return;
                        if (fe != null) {
                            if (msg != null) { msg.setText("Erreur : " + fe + "\nVérifiez la connexion et vos identifiants (Réglages)."); msg.setVisibility(View.VISIBLE); }
                            return;
                        }
                        if (msg != null) msg.setVisibility(View.GONE);
                        d.ok(fr);
                    }
                });
            }
        });
    }

    /* ---------- navigation ---------- */

    private void go(Runnable screen) {
        if (current != null) stack.add(current);
        current = screen;
        gen++;
        screen.run();
    }

    private void goRoot(Runnable screen) {
        stack.clear();
        current = screen;
        gen++;
        screen.run();
    }

    private void back() {
        if (stack.isEmpty()) { finish(); return; }
        current = stack.remove(stack.size() - 1);
        gen++;
        current.run();
    }

    @Override
    public void onBackPressed() {
        if (playerOn) { stopPlayer(); return; }
        back();
    }

    private void fresh(String title) {
        page.removeAllViews();
        lv = null; ad = null; msg = null; searchBox = null; sortBtn = null;
        TextView t = text(title, 26, TXT);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        addTo(page, t, -1, 0);
    }

    private boolean fav(String key) { return prefs.getStringSet("fav", new HashSet<String>()).contains(key); }

    private void toggleFav(Row r) {
        Set<String> s = new HashSet<String>(prefs.getStringSet("fav", new HashSet<String>()));
        String k = r.kind + ":" + r.id;
        if (s.contains(k)) { s.remove(k); r.fav = false; } else { s.add(k); r.fav = true; }
        prefs.edit().putStringSet("fav", s).apply();
        if (ad != null) ad.notifyDataSetChanged();
    }

    /* ---------- réglages ---------- */

    private void showSetup() {
        fresh("IPTV — identifiants");
        TextView hint = text("Saisissez les identifiants Xtream de votre fournisseur. Ils restent sur cet appareil.", 15, DIM);
        addTo(page, hint, -1, 6);
        final EditText h = field("Adresse du serveur (ex. http://exemple.com:8080)", host(), false);
        final EditText u = field("Utilisateur", user(), false);
        final EditText p = field("Mot de passe", pass(), true);
        addTo(page, h, dp(520), 14);
        addTo(page, u, dp(520), 6);
        addTo(page, p, dp(520), 6);
        final TextView st = text("", 15, TXT);
        addTo(page, st, -1, 8);
        final Runnable save = new Runnable() {
            public void run() {
                String a = h.getText().toString().trim();
                if (!a.isEmpty() && !a.startsWith("http://") && !a.startsWith("https://")) a = "http://" + a;
                while (a.endsWith("/")) a = a.substring(0, a.length() - 1);
                prefs.edit().putString("xt_host", a).putString("xt_user", u.getText().toString().trim())
                        .putString("xt_pass", p.getText().toString()).apply();
                cache.clear();
            }
        };
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        Button test = button("Tester", new Runnable() {
            public void run() {
                save.run();
                st.setText("Test en cours…");
                final int g = gen;
                io.execute(new Runnable() {
                    public void run() {
                        String r;
                        try {
                            JSONObject o = new JSONObject(api("", ""));
                            JSONObject ui2 = o.optJSONObject("user_info");
                            if (ui2 != null && "1".equals(String.valueOf(ui2.opt("auth")))) {
                                r = "Connecté ✓  (statut : " + ui2.optString("status", "?") + ")";
                            } else {
                                r = "Identifiants refusés par le fournisseur.";
                            }
                        } catch (Exception e) {
                            r = "Échec : " + (e.getMessage() == null ? e.toString() : e.getMessage());
                        }
                        final String fr = r;
                        ui.post(new Runnable() { public void run() { if (g == gen) st.setText(fr); } });
                    }
                });
            }
        });
        Button ok = button("Enregistrer", new Runnable() {
            public void run() {
                save.run();
                if (host().isEmpty() || user().isEmpty()) { st.setText("Adresse et utilisateur obligatoires."); return; }
                goRoot(new Runnable() { public void run() { showHome(); } });
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(250), ViewGroup.LayoutParams.WRAP_CONTENT);
        bar.addView(test, lp);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(dp(250), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.leftMargin = dp(12);
        bar.addView(ok, lp2);
        addTo(page, bar, ViewGroup.LayoutParams.WRAP_CONTENT, 10);
        h.requestFocus();
    }

    private EditText field(String hint, String val, boolean pw) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF6E6580);
        e.setTextColor(TXT);
        e.setSingleLine(true);
        e.setText(val);
        e.setInputType(pw ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
        return e;
    }

    /* ---------- accueil ---------- */

    private void showHome() {
        fresh("IPTV  ·  mode sans PC");
        TextView s = text(host().replace("http://", "").replace("https://", ""), 14, DIM);
        addTo(page, s, -1, 2);
        int w = dp(420);
        Button b1 = button("TV en direct", new Runnable() { public void run() { go(new Runnable() { public void run() { showCats("live"); } }); } });
        addTo(page, b1, w, 18);
        addTo(page, button("Films IPTV", new Runnable() { public void run() { go(new Runnable() { public void run() { showCats("vod"); } }); } }), w, 8);
        addTo(page, button("Séries IPTV", new Runnable() { public void run() { go(new Runnable() { public void run() { showCats("series"); } }); } }), w, 8);
        addTo(page, button("★ Mes chaînes favorites", new Runnable() { public void run() { go(new Runnable() { public void run() { showItems("live", "FAV", "★ Favoris"); } }); } }), w, 8);
        addTo(page, button("Réglages IPTV", new Runnable() { public void run() { go(new Runnable() { public void run() { showSetup(); } }); } }), w, 8);
        addTo(page, button("Se connecter au PC", new Runnable() {
            public void run() {
                Intent i = new Intent(IptvActivity.this, MainActivity.class);
                i.putExtra("nofb", true);
                startActivity(i);
                finish();
            }
        }), w, 8);
        b1.requestFocus();
    }

    /* ---------- listes ---------- */

    private void listPage(String title, boolean search, boolean sort) {
        fresh(title);
        sortable = sort;
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        if (search) {
            searchBox = new EditText(this);
            searchBox.setHint("Rechercher…");
            searchBox.setHintTextColor(0xFF6E6580);
            searchBox.setTextColor(TXT);
            searchBox.setSingleLine(true);
            searchBox.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                public void onTextChanged(CharSequence s, int a, int b, int c) { }
                public void afterTextChanged(Editable e) { if (ad != null) ad.filter(e.toString()); }
            });
            bar.addView(searchBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        }
        if (sort) {
            sortBtn = button("Tri : A → Z", new Runnable() {
                public void run() {
                    sortMode = (sortMode + 1) % 3;
                    applySort();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(12);
            bar.addView(sortBtn, lp);
        }
        addTo(page, bar, -1, 8);
        msg = text("", 16, DIM);
        addTo(page, msg, -1, 6);
        lv = new ListView(this);
        lv.setDivider(new ColorDrawable(0x22FFFFFF));
        lv.setDividerHeight(1);
        lv.setSelector(new ColorDrawable(0x669333EA));
        lv.setItemsCanFocus(false);
        lv.setFocusable(true);
        ad = new RowAdapter();
        lv.setAdapter(ad);
        page.addView(lv, new LinearLayout.LayoutParams(-1, 0, 1f));
    }

    private void applySort() {
        String[] names = {"Tri : A → Z", "Tri : récents", "Tri : note"};
        if (sortBtn != null) sortBtn.setText(names[sortMode]);
        sortRows(all);
        ad.setAll(all, searchBox == null ? "" : searchBox.getText().toString());
    }

    private void sortRows(ArrayList<Row> l) {
        final int m = sortMode;
        Collections.sort(l, new Comparator<Row>() {
            public int compare(Row a, Row b) {
                if (m == 1) { int c = Long.compare(b.added, a.added); if (c != 0) return c; }
                if (m == 2) { int c = Double.compare(b.rating, a.rating); if (c != 0) return c; }
                return a.key.compareTo(b.key);
            }
        });
    }

    private String kindName(String kind) {
        return kind.equals("live") ? "TV en direct" : kind.equals("vod") ? "Films IPTV" : "Séries IPTV";
    }

    private void showCats(final String kind) {
        listPage(kindName(kind), true, false);
        final String act = kind.equals("live") ? "get_live_categories" : kind.equals("vod") ? "get_vod_categories" : "get_series_categories";
        async("Chargement des catégories…", new Job() {
            public Object run() throws Exception {
                JSONArray a = arr(api(act, ""));
                ArrayList<Row> l = new ArrayList<Row>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    Row r = new Row();
                    r.kind = "cat";
                    r.id = o.optString("category_id");
                    r.title = o.optString("category_name");
                    r.key = norm(r.title);
                    l.add(r);
                }
                return l;
            }
        }, new Done() {
            @SuppressWarnings("unchecked")
            public void ok(Object o) {
                ArrayList<Row> l = (ArrayList<Row>) o;
                ArrayList<Row> top = new ArrayList<Row>();
                if (kind.equals("live")) top.add(special("FAV", "★ Favoris"));
                top.add(special("ALL", "Tout le catalogue (avec recherche)"));
                top.addAll(l);
                all = top;
                ad.setAll(all, "");
                lv.requestFocus();
                lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                    public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                        final Row r = ad.get(pos);
                        if (r == null) return;
                        go(new Runnable() { public void run() { showItems(kind, r.id, r.title); } });
                    }
                });
            }
        });
    }

    private Row special(String id, String title) {
        Row r = new Row();
        r.kind = "cat";
        r.id = id;
        r.title = title;
        r.key = "";
        return r;
    }

    private ArrayList<Row> parseItems(String kind, JSONArray a) {
        ArrayList<Row> l = new ArrayList<Row>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Row r = new Row();
            r.kind = kind;
            if (kind.equals("series")) {
                r.id = o.optString("series_id");
                r.logo = o.optString("cover");
                String y = o.optString("year", o.optString("releaseDate", ""));
                r.sub = y.length() >= 4 ? y.substring(0, 4) : "";
                r.added = o.optLong("last_modified", 0);
            } else {
                r.id = o.optString("stream_id");
                r.logo = o.optString("stream_icon");
                r.ext = o.optString("container_extension", "mp4");
                try { r.added = Long.parseLong(o.optString("added", "0")); } catch (Exception ignored) { }
            }
            r.title = o.optString("name");
            try { r.rating = Double.parseDouble(o.optString("rating", "0")); } catch (Exception ignored) { }
            if (r.rating > 0 && !kind.equals("live")) r.sub = (r.sub.isEmpty() ? "" : r.sub + "  ·  ") + "★ " + String.format(Locale.ROOT, "%.1f", r.rating);
            r.key = norm(r.title);
            r.fav = fav(kind + ":" + r.id);
            l.add(r);
        }
        return l;
    }

    private ArrayList<Row> catalog(String kind) throws Exception {
        ArrayList<Row> c = cache.get(kind);
        if (c != null) return c;
        String act = kind.equals("live") ? "get_live_streams" : kind.equals("vod") ? "get_vod_streams" : "get_series";
        c = parseItems(kind, arr(api(act, "")));
        cache.put(kind, c);
        return c;
    }

    private void showItems(final String kind, final String cat, String title) {
        listPage(title, true, !kind.equals("live"));
        if (sortBtn != null) sortBtn.setText("Tri : A → Z");
        sortMode = 0;
        final String act = kind.equals("live") ? "get_live_streams" : kind.equals("vod") ? "get_vod_streams" : "get_series";
        async(cat.equals("ALL") || cat.equals("FAV") ? "Chargement du catalogue complet (peut prendre un moment)…" : "Chargement…", new Job() {
            public Object run() throws Exception {
                if (cat.equals("ALL")) return catalog(kind);
                if (cat.equals("FAV")) {
                    ArrayList<Row> out = new ArrayList<Row>();
                    for (Row r : catalog(kind)) if (fav(kind + ":" + r.id)) out.add(r);
                    return out;
                }
                return parseItems(kind, arr(api(act, "&category_id=" + enc(cat))));
            }
        }, new Done() {
            @SuppressWarnings("unchecked")
            public void ok(Object o) {
                all = new ArrayList<Row>((ArrayList<Row>) o);
                for (Row r : all) r.fav = fav(kind + ":" + r.id);
                if (!kind.equals("live")) sortRows(all);
                ad.setAll(all, "");
                if (all.isEmpty()) {
                    msg.setText(cat.equals("FAV") ? "Aucun favori. Maintenez OK (ou touche Menu) sur une chaîne pour l'ajouter." : "Aucun résultat.");
                    msg.setVisibility(View.VISIBLE);
                }
                lv.requestFocus();
                lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                    public void onItemClick(AdapterView<?> p, View v, int pos, long id) { openItem(kind, pos); }
                });
                lv.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                    public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                        Row r = ad.get(pos);
                        if (r != null && !r.kind.equals("series")) toggleFav(r);
                        return true;
                    }
                });
            }
        });
    }

    private void openItem(String kind, int pos) {
        final Row r = ad.get(pos);
        if (r == null) return;
        if (kind.equals("series")) {
            go(new Runnable() { public void run() { showEpisodes(r); } });
            return;
        }
        playList = new ArrayList<Row>(ad.shown);
        playIdx = pos;
        playRow(r);
    }

    private void showEpisodes(final Row s) {
        listPage(s.title, false, false);
        async("Chargement des épisodes…", new Job() {
            public Object run() throws Exception {
                JSONObject o = new JSONObject(api("get_series_info", "&series_id=" + enc(s.id)));
                ArrayList<Row> l = new ArrayList<Row>();
                Object eps = o.opt("episodes");
                ArrayList<JSONObject> flat = new ArrayList<JSONObject>();
                if (eps instanceof JSONObject) {
                    JSONObject eo = (JSONObject) eps;
                    ArrayList<String> keys = new ArrayList<String>();
                    Iterator<String> it = eo.keys();
                    while (it.hasNext()) keys.add(it.next());
                    Collections.sort(keys, new Comparator<String>() {
                        public int compare(String a, String b) {
                            try { return Integer.compare(Integer.parseInt(a), Integer.parseInt(b)); } catch (Exception e) { return a.compareTo(b); }
                        }
                    });
                    for (String k : keys) {
                        JSONArray a = eo.optJSONArray(k);
                        if (a == null) continue;
                        for (int i = 0; i < a.length(); i++) { JSONObject e = a.optJSONObject(i); if (e != null) flat.add(e); }
                    }
                } else if (eps instanceof JSONArray) {
                    JSONArray ea = (JSONArray) eps;
                    for (int i = 0; i < ea.length(); i++) {
                        JSONArray a = ea.optJSONArray(i);
                        if (a == null) continue;
                        for (int j = 0; j < a.length(); j++) { JSONObject e = a.optJSONObject(j); if (e != null) flat.add(e); }
                    }
                }
                for (JSONObject e : flat) {
                    Row r = new Row();
                    r.kind = "ep";
                    r.id = e.optString("id");
                    r.ext = e.optString("container_extension", "mp4");
                    String t = e.optString("title", "");
                    r.title = "S" + e.optString("season", "?") + " · É" + e.optString("episode_num", "?") + (t.isEmpty() ? "" : "  —  " + t);
                    JSONObject inf = e.optJSONObject("info");
                    if (inf != null) {
                        r.logo = inf.optString("movie_image", "");
                        String d = inf.optString("duration", "");
                        r.sub = d;
                    }
                    r.key = norm(r.title);
                    l.add(r);
                }
                return l;
            }
        }, new Done() {
            @SuppressWarnings("unchecked")
            public void ok(Object o) {
                all = (ArrayList<Row>) o;
                ad.setAll(all, "");
                if (all.isEmpty()) { msg.setText("Aucun épisode trouvé."); msg.setVisibility(View.VISIBLE); }
                lv.requestFocus();
                lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                    public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                        playList = new ArrayList<Row>(ad.shown);
                        playIdx = pos;
                        playRow(ad.get(pos));
                    }
                });
            }
        });
    }

    /* ---------- adaptateur ---------- */

    private class RowAdapter extends BaseAdapter {
        ArrayList<Row> src = new ArrayList<Row>();
        ArrayList<Row> shown = new ArrayList<Row>();

        void setAll(ArrayList<Row> l, String q) {
            src = l;
            filter(q);
        }

        void filter(String q) {
            String n = norm(q.trim());
            shown = new ArrayList<Row>();
            for (Row r : src) {
                if (n.isEmpty() || r.key.contains(n) || r.kind.equals("cat") && r.key.isEmpty()) shown.add(r);
            }
            notifyDataSetChanged();
        }

        Row get(int i) { return i >= 0 && i < shown.size() ? shown.get(i) : null; }
        public int getCount() { return shown.size(); }
        public Object getItem(int i) { return shown.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int i, View cv, ViewGroup parent) {
            Object[] h;
            if (cv == null) {
                LinearLayout l = new LinearLayout(IptvActivity.this);
                l.setOrientation(LinearLayout.HORIZONTAL);
                l.setGravity(Gravity.CENTER_VERTICAL);
                l.setPadding(dp(10), dp(8), dp(10), dp(8));
                Img iv = new Img(IptvActivity.this);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                l.addView(iv, new LinearLayout.LayoutParams(dp(56), dp(56)));
                LinearLayout col = new LinearLayout(IptvActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView t = text("", 18, TXT);
                t.setSingleLine(true);
                t.setEllipsize(TextUtils.TruncateAt.END);
                TextView s = text("", 13, DIM);
                s.setSingleLine(true);
                col.addView(t);
                col.addView(s);
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cp.leftMargin = dp(14);
                l.addView(col, cp);
                l.setTag(new Object[]{iv, t, s});
                cv = l;
            }
            h = (Object[]) cv.getTag();
            Row r = shown.get(i);
            ((TextView) h[1]).setText((r.fav ? "★ " : "") + r.title);
            ((TextView) h[2]).setText(r.sub);
            ((TextView) h[2]).setVisibility(r.sub.isEmpty() ? View.GONE : View.VISIBLE);
            Img iv = (Img) h[0];
            iv.setVisibility(r.kind.equals("cat") ? View.GONE : View.VISIBLE);
            loadImg(iv, r.logo);
            return cv;
        }
    }

    private void loadImg(final Img iv, final String url) {
        iv.url = url == null ? "" : url;
        if (iv.url.isEmpty()) { iv.setImageDrawable(null); return; }
        Bitmap b = imgs.get(url);
        if (b != null) { iv.setImageBitmap(b); return; }
        iv.setImageDrawable(null);
        io.execute(new Runnable() {
            public void run() {
                try {
                    byte[] d = httpBytes(url);
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(d, 0, d.length, o);
                    int sample = 1;
                    while (o.outWidth / (sample * 2) >= 160 && o.outHeight / (sample * 2) >= 160) sample *= 2;
                    BitmapFactory.Options o2 = new BitmapFactory.Options();
                    o2.inSampleSize = sample;
                    final Bitmap bm = BitmapFactory.decodeByteArray(d, 0, d.length, o2);
                    if (bm == null) return;
                    imgs.put(url, bm);
                    ui.post(new Runnable() { public void run() { if (url.equals(iv.url)) iv.setImageBitmap(bm); } });
                } catch (Exception ignored) { }
            }
        });
    }

    /* ---------- lecteur ---------- */

    private void buildPlayer() {
        playerBox = new FrameLayout(this);
        playerBox.setBackgroundColor(0xFF000000);
        vv = new VideoView(this);
        FrameLayout.LayoutParams vp = new FrameLayout.LayoutParams(-1, -1);
        vp.gravity = Gravity.CENTER;
        playerBox.addView(vv, vp);
        pSpin = new ProgressBar(this);
        playerBox.addView(pSpin, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
        pTitle = text("", 20, 0xFFFFFFFF);
        pTitle.setBackgroundColor(0x99000000);
        pTitle.setPadding(dp(20), dp(12), dp(20), dp(12));
        playerBox.addView(pTitle, new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        LinearLayout bot = new LinearLayout(this);
        bot.setOrientation(LinearLayout.VERTICAL);
        bot.setBackgroundColor(0x99000000);
        bot.setPadding(dp(20), dp(10), dp(20), dp(14));
        pBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pBar.setMax(1000);
        bot.addView(pBar, new LinearLayout.LayoutParams(-1, dp(8)));
        pTime = text("", 16, 0xFFFFFFFF);
        bot.addView(pTime);
        playerBox.addView(bot, new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        pErr = text("", 20, 0xFFFFFFFF);
        pErr.setGravity(Gravity.CENTER);
        pErr.setBackgroundColor(0xCC000000);
        pErr.setPadding(dp(24), dp(16), dp(24), dp(16));
        pErr.setVisibility(View.GONE);
        playerBox.addView(pErr, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        playerBox.setVisibility(View.GONE);
        root.addView(playerBox, new FrameLayout.LayoutParams(-1, -1));

        vv.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            public void onPrepared(MediaPlayer mp) {
                pSpin.setVisibility(View.GONE);
                if (!curLive && resumeMs > 0) vv.seekTo(resumeMs);
                resumeMs = 0;
                vv.start();
                showBar();
            }
        });
        vv.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            public boolean onError(MediaPlayer mp, int what, int extra) {
                if (curAlt != null) {
                    String a = curAlt;
                    curAlt = null;
                    vv.setVideoURI(Uri.parse(a));
                    return true;
                }
                pSpin.setVisibility(View.GONE);
                pErr.setText(curLive ? "Chaîne indisponible.\nHaut / Bas pour changer de chaîne."
                        : "Lecture impossible : format non pris en charge sans le PC.\nEssayez avec le PC allumé (il convertit le format).");
                pErr.setVisibility(View.VISIBLE);
                return true;
            }
        });
        vv.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            public void onCompletion(MediaPlayer mp) {
                if (curLive) return;
                clearPos();
                if (playIdx + 1 < playList.size()) { playIdx++; playRow(playList.get(playIdx)); }
                else stopPlayer();
            }
        });
        ui.post(ticker);
    }

    private final Runnable ticker = new Runnable() {
        public void run() {
            if (playerOn) {
                long now = System.currentTimeMillis();
                if (now > barUntil) { pTitle.setVisibility(View.GONE); ((View) pBar.getParent()).setVisibility(View.GONE); }
                else updateBar();
                if (!curLive && now - lastSave > 5000 && vv.isPlaying()) { saveNow(); lastSave = now; }
            }
            ui.postDelayed(this, 500);
        }
    };

    private void showBar() {
        barUntil = System.currentTimeMillis() + 4000;
        pTitle.setVisibility(View.VISIBLE);
        ((View) pBar.getParent()).setVisibility(View.VISIBLE);
        updateBar();
    }

    private void updateBar() {
        try {
            int d = vv.getDuration(), p = vv.getCurrentPosition();
            if (curLive || d <= 0) { pBar.setProgress(0); pTime.setText(curLive ? "EN DIRECT" : fmt(p)); }
            else { pBar.setProgress((int) (1000L * p / d)); pTime.setText(fmt(p) + " / " + fmt(d)); }
        } catch (Exception ignored) { }
    }

    private String urlFor(Row r, String ext) {
        String base = host() + "/";
        String cred = Uri.encode(user()) + "/" + Uri.encode(pass()) + "/";
        if (r.kind.equals("live")) return base + "live/" + cred + r.id + "." + ext;
        if (r.kind.equals("ep")) return base + "series/" + cred + r.id + "." + r.ext;
        return base + "movie/" + cred + r.id + "." + r.ext;
    }

    private void playRow(Row r) {
        if (r == null) return;
        saveNow();
        curLive = r.kind.equals("live");
        curKey = curLive ? null : "pos_" + r.kind + "_" + r.id;
        String url = curLive ? urlFor(r, "m3u8") : urlFor(r, "");
        curAlt = curLive ? urlFor(r, "ts") : null;
        resumeMs = 0;
        if (curKey != null) {
            int p = prefs.getInt(curKey, 0);
            if (p > 30000) resumeMs = p - 5000;
        }
        playerOn = true;
        playerBox.setVisibility(View.VISIBLE);
        page.setVisibility(View.GONE);
        pErr.setVisibility(View.GONE);
        pSpin.setVisibility(View.VISIBLE);
        pTitle.setText(r.title);
        playerBox.requestFocus();
        vv.setVideoURI(Uri.parse(url));
        showBar();
    }

    private void saveNow() {
        if (!playerOn || curLive || curKey == null) return;
        try {
            int p = vv.getCurrentPosition(), d = vv.getDuration();
            if (p > 0 && d > 0) {
                if (p > d - 60000) prefs.edit().remove(curKey).apply();
                else prefs.edit().putInt(curKey, p).apply();
            }
        } catch (Exception ignored) { }
    }

    private void clearPos() {
        if (curKey != null) prefs.edit().remove(curKey).apply();
    }

    private void stopPlayer() {
        saveNow();
        playerOn = false;
        try { vv.stopPlayback(); } catch (Exception ignored) { }
        playerBox.setVisibility(View.GONE);
        page.setVisibility(View.VISIBLE);
        if (lv != null) lv.requestFocus();
    }

    private void zap(int d) {
        int n = playIdx + d;
        if (n < 0 || n >= playList.size()) return;
        playIdx = n;
        playRow(playList.get(n));
        if (lv != null) lv.setSelection(n);
    }

    private void seek(int ms) {
        try {
            int d = vv.getDuration();
            int p = Math.max(0, Math.min(d > 0 ? d - 1000 : Integer.MAX_VALUE, vv.getCurrentPosition() + ms));
            vv.seekTo(p);
        } catch (Exception ignored) { }
        showBar();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (playerOn && k != KeyEvent.KEYCODE_BACK) {
            boolean handled = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT
                    || k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                    || k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || k == KeyEvent.KEYCODE_MEDIA_PLAY || k == KeyEvent.KEYCODE_MEDIA_PAUSE
                    || k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || k == KeyEvent.KEYCODE_MEDIA_REWIND
                    || k == KeyEvent.KEYCODE_CHANNEL_UP || k == KeyEvent.KEYCODE_CHANNEL_DOWN;
            if (!handled) return super.dispatchKeyEvent(e);
            if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
            int step = e.getRepeatCount() > 3 ? 30000 : 10000;
            switch (k) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_CHANNEL_UP:
                    if (curLive) zap(-1); else showBar();
                    break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                    if (curLive) zap(1); else showBar();
                    break;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (curLive) showBar(); else seek(-step);
                    break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (curLive) showBar(); else seek(step);
                    break;
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    if (!curLive) seek(-30000);
                    break;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    if (!curLive) seek(30000);
                    break;
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    vv.start();
                    showBar();
                    break;
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    vv.pause();
                    showBar();
                    break;
                default: // OK / lecture-pause
                    if (curLive) showBar();
                    else { if (vv.isPlaying()) vv.pause(); else vv.start(); showBar(); }
            }
            return true;
        }
        if (!playerOn && k == KeyEvent.KEYCODE_MENU && e.getAction() == KeyEvent.ACTION_DOWN && lv != null && ad != null) {
            Row r = ad.get(lv.getSelectedItemPosition());
            if (r != null && r.kind.equals("live")) { toggleFav(r); return true; }
        }
        return super.dispatchKeyEvent(e);
    }
}
