package com.kx.voicehook.source;

import com.kx.voicehook.LogX;
import com.kx.voicehook.net.Http;
import com.kx.voicehook.net.MediaItem;

import org.json.JSONObject;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextAction;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeJSON;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.json.JsonParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 脚本执行引擎（Rhino）。
 *
 * <p>一个脚本 = 一个源：{@code search(ctx)} 负责搜索，{@code resolve(item, ctx)} 负责换播放地址。
 *
 * <pre>
 * function search(ctx) {
 *   var res = ctx.request("https://api/search?kw=" + ctx.encode(ctx.keyword));
 *   var songs = ctx.parse(res.body).songs;
 *   var out = [];
 *   for (var i = 0; i &lt; songs.length; i++) {
 *     out.push({ id: songs[i].id, title: songs[i].name, media: "" });
 *   }
 *   return { items: out, hasMore: songs.length &gt;= ctx.limit };  // 也可以直接返回数组
 * }
 * </pre>
 *
 * <p>能力清单见 {@link #fillContext}：网络、编解码、哈希、正则、时间、随机、脚本级存储、
 * alert / toast / log 都在 ctx 上，脚本不需要（也拿不到）Java 反射。
 */
public final class JsSource {

    /** 单次网络请求默认超时 */
    private static final int TIMEOUT_MS = 20000;
    /** 单页最多返回多少条 */
    private static final int MAX_RESULTS = 100;
    /** 脚本文件大小上限 */
    private static final int MAX_SCRIPT_BYTES = 2 * 1024 * 1024;
    /** sleep 上限，别让脚本把宿主线程睡死 */
    private static final int MAX_SLEEP_MS = 10000;

    /** 指令配额：正常脚本远远用不到，死循环会撞上 */
    private static final int INSTRUCTION_CHECK_INTERVAL = 100_000;
    private static final long INSTRUCTION_QUOTA = 120_000_000L;

    /** 任何 Java 类都不给脚本看：能力只从 ctx 走 */
    private static final ClassShutter NO_JAVA = new ClassShutter() {
        @Override
        public boolean visibleToScripts(String fullClassName) {
            return false;
        }
    };

    /** 脚本要弹窗/存东西时用的桥，由悬浮窗装上；没有就只写日志 */
    public interface UiBridge {
        void alert(String title, String message);

        /** 阻塞式确认框：脚本线程等用户点完再往下走 */
        boolean confirm(String title, String message);

        /** 阻塞式输入框：取消返回 null */
        String prompt(String title, String message, String defaultValue);

        void toast(String message);

        /** 脚本级持久化用（SharedPreferences 之类） */
        android.content.Context context();
    }

    private static volatile UiBridge sBridge;
    /** 宿主进程的 Application context：没有悬浮窗时也能读脚本存储 */
    private static volatile android.content.Context sAppContext;

    private static final ThreadLocal<long[]> COUNTER = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[]{0L};
        }
    };

    private static final ThreadLocal<Params> PARAMS = new ThreadLocal<Params>() {
        @Override
        protected Params initialValue() {
            return new Params();
        }
    };

    private static final ContextFactory FACTORY = new ContextFactory() {
        @Override
        protected Context makeContext() {
            Context cx = super.makeContext();
            // Android 上没有字节码生成能力，必须走解释模式
            cx.setOptimizationLevel(-1);
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setClassShutter(NO_JAVA);
            cx.setInstructionObserverThreshold(INSTRUCTION_CHECK_INTERVAL);
            return cx;
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            long[] box = COUNTER.get();
            box[0] += instructionCount;
            if (box[0] > INSTRUCTION_QUOTA) {
                throw new RuntimeException("脚本执行太久（疑似死循环），已中止");
            }
        }

        @Override
        protected boolean hasFeature(Context cx, int featureIndex) {
            if (featureIndex == Context.FEATURE_ENHANCED_JAVA_ACCESS) {
                return false;
            }
            return super.hasFeature(cx, featureIndex);
        }
    };

    private JsSource() {
    }

    public static void setUiBridge(UiBridge bridge) {
        sBridge = bridge;
    }

    public static void setAppContext(android.content.Context context) {
        if (context != null) {
            sAppContext = context.getApplicationContext() == null
                    ? context : context.getApplicationContext();
        }
    }

    // ---------------- 对外入口 ----------------

    /** 脚本声明的分组（图片页的「搞笑表情包 / 自愈表情包」这类），音乐脚本也可以用来做榜单分类 */
    public static final class Group {
        public final String id;
        public final String name;
        public final String cover;
        public final int count;

        public Group(String id, String name, String cover, int count) {
            this.id = id;
            this.name = name;
            this.cover = cover;
            this.count = count;
        }
    }

    /** 一页搜索结果：items + 还有没有下一页 + 分组/排序/布局 */
    public static final class Page {
        public final List<MediaItem> items;
        public final boolean hasMore;
        /** 分组（脚本不声明就是空表，UI 不显示分组条） */
        public final List<Group> groups;
        /** 可选的排序方式（上传时间 / 热度…），空表表示脚本不提供排序 */
        public final List<Group> sorts;
        /** list / waterfall，空串表示脚本没要求 */
        public final String layout;

        public Page(List<MediaItem> items, boolean hasMore) {
            this(items, hasMore, null, null, "");
        }

        public Page(List<MediaItem> items, boolean hasMore,
                    List<Group> groups, List<Group> sorts, String layout) {
            this.items = items;
            this.hasMore = hasMore;
            this.groups = groups == null ? new ArrayList<Group>() : groups;
            this.sorts = sorts == null ? new ArrayList<Group>() : sorts;
            this.layout = layout == null ? "" : layout;
        }
    }

    public static List<MediaItem> search(JSONObject provider, String kind, String keyword,
                                         int page, int limit) throws Exception {
        return page(provider, kind, keyword, page, limit).items;
    }

    /**
     * 执行脚本的 {@code search(ctx)}，并把「还有没有下一页」一起带回来。
     *
     * <p>hasMore 判定：脚本返回 {@code {items, hasMore}} 就听脚本的；
     * 返回普通数组时，只要这一页装满了就认为还有下一页（滚到底会继续要）。
     */
    public static Page page(JSONObject provider, String kind, String keyword,
                            int page, int limit) throws Exception {
        return page(provider, kind, keyword, page, limit, "", "");
    }

    public static Page page(JSONObject provider, String kind, String keyword,
                            int page, int limit, String group, String sort) throws Exception {
        final File file = scriptFile(provider);
        final String text = readText(file);
        final String label = provider == null ? file.getName() : provider.optString("label", file.getName());
        final String sourceId = provider == null ? "" : provider.optString("id", "");
        final String scriptPath = file.getAbsolutePath();
        final int useLimit = Math.max(1, Math.min(MAX_RESULTS, limit));
        final boolean rootHasResolve = hasResolve(text);

        final List<MediaItem> out = new ArrayList<>();
        final boolean[] hasMore = new boolean[]{false};
        final boolean[] explicitMore = new boolean[]{false};
        final List<Group> groups = new ArrayList<>();
        final List<Group> sorts = new ArrayList<>();
        final String[] layout = new String[]{""};
        Params p = PARAMS.get();
        p.reset();
        p.keyword = keyword == null ? "" : keyword.trim();
        p.group = group == null ? "" : group;
        p.sort = sort == null ? "" : sort;
        p.home = p.keyword.isEmpty();
        p.page = Math.max(1, page);
        p.limit = useLimit;
        p.kind = kind;
        p.sourceId = sourceId;
        p.scriptName = label;

        run(file, text, new Body() {
            @Override
            public Object invoke(Context cx, Scriptable scope, Scriptable ctxObj, Host host) {
                Function search = function(scope, "search");
                Function homeFn = homeFunction(scope);
                Function fn;
                if (p.home && homeFn != null) {
                    fn = homeFn;
                } else if (search != null) {
                    fn = search;
                } else if (homeFn != null) {
                    fn = homeFn;
                } else {
                    throw new IllegalStateException("脚本里没有 search(ctx) 函数");
                }
                Object result = fn.call(cx, scope, scope, new Object[]{ctxObj});

                // 允许 { items: [...], hasMore: true } 这种带分页信息的返回
                Object listRaw = result;
                Scriptable asObj = asScriptable(result);
                if (asObj != null && !(result instanceof NativeArray)) {
                    Object itemsProp = asObj.get("items", asObj);
                    if (itemsProp != Scriptable.NOT_FOUND && itemsProp != Undefined.instance) {
                        listRaw = itemsProp;
                        Object more = asObj.get("hasMore", asObj);
                        if (more != Scriptable.NOT_FOUND && more != Undefined.instance) {
                            hasMore[0] = truthy(more);
                            explicitMore[0] = true;
                        }
                    }
                    // 图片页的分组 / 排序 / 布局：脚本给了就用，没给就什么都不显示
                    readGroups(asObj.get("groups", asObj), groups);
                    readGroups(asObj.get("sorts", asObj), sorts);
                    Object layoutProp = asObj.get("layout", asObj);
                    if (layoutProp != Scriptable.NOT_FOUND && layoutProp != Undefined.instance) {
                        layout[0] = str(layoutProp);
                    }
                }

                Scriptable array = asScriptable(listRaw);
                if (array == null) {
                    throw new IllegalStateException("search(ctx) 必须返回数组或 {items:[...]}，实际返回："
                            + Context.toString(result));
                }
                long len = length(array);
                for (long i = 0; i < len && out.size() < useLimit; i++) {
                    Scriptable row = asScriptable(array.get((int) i, array));
                    if (row == null) {
                        continue;
                    }
                    MediaItem item = toItem(row, cx, scope, kind, sourceId, label,
                            rootHasResolve, scriptPath);
                    if (item.mediaUrl.isEmpty() && item.coverUrl.isEmpty()
                            && item.resolveUrl.isEmpty() && !item.isSearchShortcut()) {
                        continue;
                    }
                    out.add(item);
                }
                // 脚本没明确说 hasMore 时，按「这页装满了」推断
                if (!explicitMore[0]) {
                    hasMore[0] = !out.isEmpty() && out.size() >= useLimit;
                }
                return null;
            }
        });
        LogX.i("脚本搜索完成 " + label + "：第 " + page + " 页 " + out.size()
                + " 条" + (hasMore[0] ? "（还有更多）" : ""));
        return new Page(out, hasMore[0], groups, sorts, layout[0]);
    }

    /** groups/sorts 都能写成 [{id,name,count,cover}]，也可以直接写 ["热度","时间"] 这种字符串数组 */
    private static void readGroups(Object raw, List<Group> out) {
        Scriptable arr = asScriptable(raw);
        if (arr == null) {
            return;
        }
        long len = length(arr);
        for (long i = 0; i < len; i++) {
            Object one = arr.get((int) i, arr);
            if (one instanceof Scriptable) {
                Scriptable row = (Scriptable) one;
                String id = str(row.get("id", row));
                String name = str(row.get("name", row));
                if (name.isEmpty()) {
                    name = id;
                }
                if (name.isEmpty()) {
                    continue;
                }
                out.add(new Group(id.isEmpty() ? name : id, name,
                        str(row.get("cover", row)), (int) num(row.get("count", row))));
            } else {
                String name = str(one);
                if (!name.isEmpty()) {
                    out.add(new Group(name, name, "", 0));
                }
            }
        }
    }

    /**
     * 执行脚本的 {@code resolve(item, ctx)}，返回可直接播放的地址。
     * 同时把脚本给的请求头写回 item.headers（试听/下载都靠它带 Referer）。
     */
    public static String resolve(final MediaItem item) throws Exception {
        return resolve(item, null);
    }

    /**
     * 带音质的解析：{@code quality} 非空时作为第三个参数传给脚本的
     * {@code resolve(item, ctx, quality)}（脚本没声明第三个参数也不受影响），
     * 音乐脚本据此向接口请求指定音质档位（下载功能用，试听仍走无音质的 {@link #resolve}）。
     */
    public static String resolve(final MediaItem item, final String quality) throws Exception {
        if (item == null) {
            throw new IllegalStateException("条目为空");
        }
        if (item.scriptPath == null || item.scriptPath.isEmpty()) {
            throw new IllegalStateException("条目没有记录来源脚本，无法解析播放地址");
        }
        final File file = new File(item.scriptPath);
        final String text = readText(file);

        Params p = PARAMS.get();
        p.reset();
        p.keyword = item.title;
        p.page = 1;
        p.limit = 1;
        p.kind = item.kind;
        p.sourceId = item.sourceId;
        p.scriptName = file.getName();

        final String[] resolved = new String[]{""};
        run(file, text, new Body() {
            @Override
            public Object invoke(Context cx, Scriptable scope, Scriptable ctxObj, Host host) {
                Function fn = function(scope, "resolve");
                if (fn == null) {
                    if (!item.mediaUrl.isEmpty()) {
                        // 没有脚本 resolve：条目自带直链。带音质请求时直链与音质无关，
                        // 只能原样返回（调用方据此知道该源不支持音质选择）
                        resolved[0] = item.mediaUrl;
                        return null;
                    }
                    throw new IllegalStateException("脚本没有 resolve(item, ctx) 函数，也没有返回 media 直链");
                }
                Scriptable obj = cx.newObject(scope);
                ScriptableObject.putProperty(obj, "id", item.id);
                ScriptableObject.putProperty(obj, "title", item.title);
                ScriptableObject.putProperty(obj, "subtitle", item.subtitle);
                ScriptableObject.putProperty(obj, "cover", item.coverUrl);
                ScriptableObject.putProperty(obj, "media", item.mediaUrl);
                ScriptableObject.putProperty(obj, "duration", item.durationMs);
                ScriptableObject.putProperty(obj, "kind", item.kind);
                ScriptableObject.putProperty(obj, "extra", item.extra);
                Object[] args = quality == null || quality.isEmpty()
                        ? new Object[]{obj, ctxObj}
                        : new Object[]{obj, ctxObj, quality};
                Object result = fn.call(cx, scope, scope, args);

                String url = "";
                Scriptable ret = asScriptable(result);
                if (ret != null) {
                    url = str(ret.get("url", ret));
                    if (url.isEmpty()) {
                        url = str(ret.get("media", ret));
                    }
                    Map<String, String> headers = headersOf(ret.get("headers", ret));
                    if (!headers.isEmpty()) {
                        item.headers.putAll(headers);
                    }
                } else if (result != null && !Undefined.instance.equals(result)) {
                    url = Context.toString(result);
                }
                if (!MediaItem.isHttp(url)) {
                    throw new IllegalStateException("resolve 没有返回 http(s) 地址"
                            + (url.isEmpty() ? "" : "（返回的是 " + url + "）"));
                }
                resolved[0] = url;
                return null;
            }
        });
        if (resolved[0].isEmpty()) {
            throw new IllegalStateException("脚本没有解析出播放地址");
        }
        return resolved[0];
    }

    /** 脚本里是否有 resolve 函数（决定条目要不要走二次解析） */
    public static boolean hasResolve(String text) {
        if (text == null) {
            return false;
        }
        return text.matches("(?s).*\\bfunction\\s+resolve\\s*\\(.*")
                || text.matches("(?s).*\\bresolve\\s*[:=]\\s*function\\s*\\(.*");
    }

    /**
     * 读脚本声明的音质档位：{@code qualities()} 返回数组，元素可以是
     * 字符串（值=显示名）或 {@code {value, label}} 对象，顺序即「从高到低」。
     * 没有声明该函数返回 null（调用方就没有音质可选，下载按钮退化为直接下载）。
     */
    public static String[][] qualities(final String scriptPath) throws Exception {
        if (scriptPath == null || scriptPath.isEmpty()) {
            return null;
        }
        final File file = new File(scriptPath);
        final String text = readText(file);
        if (!text.matches("(?s).*\\bfunction\\s+qualities\\s*\\(.*")
                && !text.matches("(?s).*\\bqualities\\s*[:=]\\s*function\\s*\\(.*")) {
            return null;
        }

        Params p = PARAMS.get();
        p.reset();
        p.kind = "music";
        p.scriptName = file.getName();

        final Object[] holder = new Object[]{null};
        run(file, text, new Body() {
            @Override
            public Object invoke(Context cx, Scriptable scope, Scriptable ctxObj, Host host) {
                Function fn = function(scope, "qualities");
                if (fn == null) {
                    return null;
                }
                holder[0] = fn.call(cx, scope, scope, new Object[]{});
                return null;
            }
        });
        Scriptable arr = asScriptable(holder[0]);
        if (arr == null) {
            return null;
        }
        java.util.List<String[]> out = new java.util.ArrayList<>();
        int i = 0;
        while (true) {
            Object row;
            try {
                row = arr.get(i, arr);
            } catch (Throwable bad) {
                break;
            }
            // Rhino 数组越界 get 不抛异常也不返回 null，而是返回内部哨兵
            // UniqueTag.NOT_FOUND —— 不拦住就会把 "org.mozilla.javascript.
            // UniqueTag@xxx: NOT_FOUND" 当成档位渲染进选择浮层（1.0.110 实测）
            if (row == null || row == org.mozilla.javascript.UniqueTag.NOT_FOUND
                    || Undefined.instance.equals(row)) {
                break;
            }
            String value;
            String label;
            Scriptable obj = asScriptable(row);
            if (obj != null) {
                value = str(obj.get("value", obj));
                if (value.isEmpty()) {
                    value = str(obj.get("id", obj));
                }
                label = str(obj.get("label", obj));
                if (label.isEmpty()) {
                    label = str(obj.get("name", obj));
                }
            } else {
                value = Context.toString(row);
                label = value;
            }
            if (!value.isEmpty()) {
                out.add(new String[]{value, label.isEmpty() ? value : label});
            }
            i++;
            if (i > 64) {
                break;  // 档位不可能这么多，防御脚本写坏导致死循环
            }
        }
        return out.isEmpty() ? null : out.toArray(new String[0][]);
    }

    // ---------------- 运行器 ----------------

    private interface Body {
        Object invoke(Context cx, Scriptable scope, Scriptable ctxObj, Host host);
    }

    private static final class Params {
        String keyword = "";
        int page = 1;
        int limit = 10;
        String kind = "music";
        String sourceId = "";
        String scriptName = "";
        /** 没有关键词（打开页面/清空搜索框）时为 true，脚本可以据此返回榜单/推荐 */
        boolean home = false;
        /** 图片页当前选中的分组（脚本自定义，空串=全部） */
        String group = "";
        /** 当前排序方式（脚本自定义，空串=默认） */
        String sort = "";
        /** 脚本内部 cookie jar（仅本次运行有效，跨运行请用 store） */
        final Map<String, String> cookies = new LinkedHashMap<>();

        void reset() {
            keyword = "";
            page = 1;
            limit = 10;
            kind = "music";
            sourceId = "";
            scriptName = "";
            home = false;
            group = "";
            sort = "";
            cookies.clear();
        }
    }

    private static void run(File file, final String source, final Body body) {
        long[] box = COUNTER.get();
        box[0] = 0L;
        final String name = file.getName();
        FACTORY.call(new ContextAction() {
            @Override
            public Object run(Context cx) {
                Scriptable scope = cx.initSafeStandardObjects();
                Scriptable ctxObj = cx.newObject(scope);
                Host host = new Host(cx, scope);
                fillContext(ctxObj, host);
                installGlobals(scope, host);
                cx.evaluateString(scope, source, name, 1, null);
                return body.invoke(cx, scope, ctxObj, host);
            }
        });
    }

    private static void fillContext(Scriptable ctxObj, Host host) {
        Params p = PARAMS.get();
        ScriptableObject.putProperty(ctxObj, "keyword", p.keyword);
        ScriptableObject.putProperty(ctxObj, "page", p.page);
        ScriptableObject.putProperty(ctxObj, "limit", p.limit);
        ScriptableObject.putProperty(ctxObj, "kind", p.kind);
        ScriptableObject.putProperty(ctxObj, "sourceId", p.sourceId);
        ScriptableObject.putProperty(ctxObj, "scriptName", p.scriptName);
        // 没有关键词 = 首页/榜单模式，脚本据此决定请求榜单接口还是搜索接口
        ScriptableObject.putProperty(ctxObj, "home", p.home);
        ScriptableObject.putProperty(ctxObj, "group", p.group);
        ScriptableObject.putProperty(ctxObj, "sort", p.sort);

        // 网络
        ScriptableObject.putProperty(ctxObj, "request", host.fnRequest());
        ScriptableObject.putProperty(ctxObj, "get", host.fnGet());
        ScriptableObject.putProperty(ctxObj, "post", host.fnPost());
        ScriptableObject.putProperty(ctxObj, "getJson", host.fnGetJson());
        ScriptableObject.putProperty(ctxObj, "postJson", host.fnPostJson());
        // 编解码
        ScriptableObject.putProperty(ctxObj, "encode", host.fnEncode());
        ScriptableObject.putProperty(ctxObj, "decode", host.fnDecode());
        ScriptableObject.putProperty(ctxObj, "b64", host.fnBase64Encode());
        ScriptableObject.putProperty(ctxObj, "b64d", host.fnBase64Decode());
        ScriptableObject.putProperty(ctxObj, "hex", host.fnHex());
        ScriptableObject.putProperty(ctxObj, "unhex", host.fnUnhex());
        // 哈希
        ScriptableObject.putProperty(ctxObj, "md5", host.fnHash("MD5", "md5"));
        ScriptableObject.putProperty(ctxObj, "sha1", host.fnHash("SHA-1", "sha1"));
        ScriptableObject.putProperty(ctxObj, "sha256", host.fnHash("SHA-256", "sha256"));
        ScriptableObject.putProperty(ctxObj, "hmacSha1", host.fnHmac("HmacSHA1", "hmacSha1"));
        ScriptableObject.putProperty(ctxObj, "hmacSha256", host.fnHmac("HmacSHA256", "hmacSha256"));
        // 文本
        ScriptableObject.putProperty(ctxObj, "parse", host.fnParse());
        ScriptableObject.putProperty(ctxObj, "stringify", host.fnStringify());
        ScriptableObject.putProperty(ctxObj, "json", host.fnStringify());
        ScriptableObject.putProperty(ctxObj, "match", host.fnMatch());
        ScriptableObject.putProperty(ctxObj, "matchAll", host.fnMatchAll());
        ScriptableObject.putProperty(ctxObj, "replace", host.fnReplace());
        // 时间 / 随机
        ScriptableObject.putProperty(ctxObj, "now", host.fnNow());
        ScriptableObject.putProperty(ctxObj, "time", host.fnTime());
        ScriptableObject.putProperty(ctxObj, "random", host.fnRandom());
        ScriptableObject.putProperty(ctxObj, "uuid", host.fnUuid());
        ScriptableObject.putProperty(ctxObj, "sleep", host.fnSleep());
        // 输出 / 存储
        ScriptableObject.putProperty(ctxObj, "log", host.fnLog());
        ScriptableObject.putProperty(ctxObj, "alert", host.fnAlert());
        ScriptableObject.putProperty(ctxObj, "confirm", host.fnConfirm());
        ScriptableObject.putProperty(ctxObj, "prompt", host.fnPrompt());
        ScriptableObject.putProperty(ctxObj, "toast", host.fnToast());
        ScriptableObject.putProperty(ctxObj, "store", host.storeObject());
    }

    /** 让脚本可以直接写 alert(...) / log(...) / toast(...) / console.log(...) */
    private static void installGlobals(Scriptable scope, Host host) {
        ScriptableObject.putProperty(scope, "alert", host.fnAlert());
        ScriptableObject.putProperty(scope, "confirm", host.fnConfirm());
        ScriptableObject.putProperty(scope, "prompt", host.fnPrompt());
        ScriptableObject.putProperty(scope, "log", host.fnLog());
        ScriptableObject.putProperty(scope, "toast", host.fnToast());
        ScriptableObject.putProperty(scope, "sleep", host.fnSleep());

        Scriptable console = host.cx.newObject(scope);
        ScriptableObject.putProperty(console, "log", host.fnLog());
        ScriptableObject.putProperty(console, "info", host.fnLog());
        ScriptableObject.putProperty(console, "warn", host.fnLog());
        ScriptableObject.putProperty(console, "error", host.fnLog());
        ScriptableObject.putProperty(console, "debug", host.fnLog());
        ScriptableObject.putProperty(scope, "console", console);
    }

    // ---------------- ctx 宿主函数 ----------------

    private static final class Host {
        final Context cx;
        final Scriptable scope;

        Host(Context cx, Scriptable scope) {
            this.cx = cx;
            this.scope = scope;
        }

        Scriptable response(Http.Response res) {
            return response(res, null);
        }

        Scriptable response(Http.Response res, String rawText) {
            Scriptable o = cx.newObject(scope);
            String body = rawText != null ? rawText
                    : (res == null || res.body == null ? "" : res.body);
            ScriptableObject.putProperty(o, "ok", res != null && res.ok());
            ScriptableObject.putProperty(o, "status", res == null ? 0 : res.code);
            ScriptableObject.putProperty(o, "body", body);
            ScriptableObject.putProperty(o, "text", body);
            ScriptableObject.putProperty(o, "type", res == null || res.contentType == null
                    ? "" : res.contentType);
            ScriptableObject.putProperty(o, "headers", objectOf(res == null ? null : res.headers));
            ScriptableObject.putProperty(o, "cookies", objectOf(cookiesFrom(res)));

            // res.json() 直接拿到对象，省一次 ctx.parse
            final String captured = body;
            ScriptableObject.putProperty(o, "json", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (captured == null || captured.trim().isEmpty()) {
                        throw new IllegalStateException("响应为空，没有 JSON 可解析");
                    }
                    try {
                        return new JsonParser(cx, scope).parseValue(captured);
                    } catch (Throwable t) {
                        throw new IllegalStateException("响应不是合法的 JSON：" + preview(captured));
                    }
                }

                @Override
                public String getFunctionName() {
                    return "json";
                }
            });
            return o;
        }

        Scriptable objectOf(Map<String, String> map) {
            Scriptable o = cx.newObject(scope);
            if (map != null) {
                for (Map.Entry<String, String> e : map.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        ScriptableObject.putProperty(o, e.getKey(), e.getValue());
                    }
                }
            }
            return o;
        }

        BaseFunction fnGet() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String url = arg(args, 0);
                    Map<String, String> headers = headersOf(argRaw(args, 1));
                    Http.Response res = exec(url, "GET", headers, null, TIMEOUT_MS);
                    if (res == null || !res.ok()) {
                        throw new IllegalStateException("请求失败 HTTP "
                                + (res == null ? 0 : res.code) + "：" + trim(url));
                    }
                    return res.body == null ? "" : res.body;
                }

                @Override
                public String getFunctionName() {
                    return "get";
                }
            };
        }

        BaseFunction fnPost() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String url = arg(args, 0);
                    String body = arg(args, 1);
                    Map<String, String> headers = headersOf(argRaw(args, 2));
                    Http.Response res = exec(url, "POST", headers, body, TIMEOUT_MS);
                    if (res == null || !res.ok()) {
                        throw new IllegalStateException("请求失败 HTTP "
                                + (res == null ? 0 : res.code) + "：" + trim(url));
                    }
                    return res.body == null ? "" : res.body;
                }

                @Override
                public String getFunctionName() {
                    return "post";
                }
            };
        }

        BaseFunction fnGetJson() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String text = Context.toString(ctxCall(fnGet(), args));
                    return parseJson(cx, scope, text);
                }

                @Override
                public String getFunctionName() {
                    return "getJson";
                }
            };
        }

        BaseFunction fnPostJson() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String text = Context.toString(ctxCall(fnPost(), args));
                    return parseJson(cx, scope, text);
                }

                @Override
                public String getFunctionName() {
                    return "postJson";
                }
            };
        }

        Object ctxCall(BaseFunction fn, Object[] args) {
            return fn.call(cx, scope, scope, args);
        }

        Object parseJson(Context cx, Scriptable scope, String text) {
            if (text == null || text.trim().isEmpty()) {
                throw new IllegalStateException("响应为空");
            }
            try {
                return new JsonParser(cx, scope).parseValue(text);
            } catch (Throwable t) {
                throw new IllegalStateException("响应不是合法的 JSON：" + preview(text));
            }
        }

        BaseFunction fnRequest() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String url = arg(args, 0);
                    Scriptable opts = asScriptable(argRaw(args, 1));
                    String method = "GET";
                    String body = null;
                    Map<String, String> headers = new LinkedHashMap<>();
                    int timeout = TIMEOUT_MS;
                    boolean useCookies = false;

                    if (opts != null) {
                        String m = str(opts.get("method", opts));
                        if (!m.isEmpty()) {
                            method = m.toUpperCase(Locale.ROOT);
                        }
                        String b = str(opts.get("body", opts));
                        if (!b.isEmpty()) {
                            body = b;
                        }
                        Scriptable form = asScriptable(opts.get("form", opts));
                        if (form != null) {
                            body = formEncode(form);
                            method = "POST";
                            putIfAbsent(headers, "Content-Type",
                                    "application/x-www-form-urlencoded");
                        }
                        Object jsonOpt = opts.get("json", opts);
                        if (jsonOpt != Scriptable.NOT_FOUND && jsonOpt != Undefined.instance
                                && jsonOpt != null) {
                            body = stringify(cx, scope, jsonOpt);
                            if (body == null) {
                                body = Context.toString(jsonOpt);
                            }
                            method = "POST";
                            putIfAbsent(headers, "Content-Type", "application/json");
                        }
                        Map<String, String> extra = headersOf(opts.get("headers", opts));
                        headers.putAll(extra);
                        Object t = opts.get("timeoutMs", opts);
                        if (t instanceof Number) {
                            int v = ((Number) t).intValue();
                            if (v > 0) {
                                timeout = v;
                            }
                        }
                        useCookies = truthy(opts.get("cookies", opts));
                    }

                    if (useCookies) {
                        String jar = cookieHeader();
                        if (!jar.isEmpty()) {
                            putIfAbsent(headers, "Cookie", jar);
                        }
                    }
                    Http.Response res = exec(url, method, headers, body, timeout);
                    if (useCookies) {
                        absorbCookies(res);
                    }
                    return response(res);
                }

                @Override
                public String getFunctionName() {
                    return "request";
                }
            };
        }

        BaseFunction fnEncode() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        return URLEncoder.encode(arg(args, 0), "UTF-8");
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "encode";
                }
            };
        }

        BaseFunction fnDecode() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        return URLDecoder.decode(arg(args, 0), "UTF-8");
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "decode";
                }
            };
        }

        BaseFunction fnParse() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return parseJson(cx, scope, arg(args, 0));
                }

                @Override
                public String getFunctionName() {
                    return "parse";
                }
            };
        }

        BaseFunction fnStringify() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String text = stringify(cx, scope, argRaw(args, 0));
                    return text == null ? "" : text;
                }

                @Override
                public String getFunctionName() {
                    return "stringify";
                }
            };
        }

        BaseFunction fnBase64Encode() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        return android.util.Base64.encodeToString(
                                arg(args, 0).getBytes(StandardCharsets.UTF_8),
                                android.util.Base64.NO_WRAP);
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "b64";
                }
            };
        }

        BaseFunction fnBase64Decode() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        byte[] data = android.util.Base64.decode(arg(args, 0),
                                android.util.Base64.DEFAULT);
                        return new String(data, StandardCharsets.UTF_8);
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "b64d";
                }
            };
        }

        BaseFunction fnHex() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    byte[] data = arg(args, 0).getBytes(StandardCharsets.UTF_8);
                    StringBuilder sb = new StringBuilder(data.length * 2);
                    for (byte b : data) {
                        sb.append(String.format(Locale.US, "%02x", b));
                    }
                    return sb.toString();
                }

                @Override
                public String getFunctionName() {
                    return "hex";
                }
            };
        }

        BaseFunction fnUnhex() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String hex = arg(args, 0);
                    try {
                        byte[] data = new byte[hex.length() / 2];
                        for (int i = 0; i + 1 < hex.length(); i += 2) {
                            data[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
                        }
                        return new String(data, StandardCharsets.UTF_8);
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "unhex";
                }
            };
        }

        BaseFunction fnHash(final String algorithm, final String fnName) {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        MessageDigest md = MessageDigest.getInstance(algorithm);
                        return hex(md.digest(arg(args, 0).getBytes(StandardCharsets.UTF_8)));
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return fnName;
                }
            };
        }

        BaseFunction fnHmac(final String algorithm, final String fnName) {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        Mac mac = Mac.getInstance(algorithm);
                        mac.init(new SecretKeySpec(arg(args, 0).getBytes(StandardCharsets.UTF_8),
                                algorithm));
                        return hex(mac.doFinal(arg(args, 1).getBytes(StandardCharsets.UTF_8)));
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return fnName;
                }
            };
        }

        BaseFunction fnMatch() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String text = arg(args, 0);
                    String pattern = arg(args, 1);
                    int group = args != null && args.length > 2 ? (int) num(args[2]) : 0;
                    try {
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile(pattern, java.util.regex.Pattern.DOTALL).matcher(text);
                        if (!m.find()) {
                            return "";
                        }
                        if (group < 0 || group > m.groupCount()) {
                            return "";
                        }
                        String v = m.group(group);
                        return v == null ? "" : v;
                    } catch (Throwable t) {
                        return "";
                    }
                }

                @Override
                public String getFunctionName() {
                    return "match";
                }
            };
        }

        BaseFunction fnMatchAll() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String text = arg(args, 0);
                    String pattern = arg(args, 1);
                    int group = args != null && args.length > 2 ? (int) num(args[2]) : 0;
                    Scriptable out = cx.newArray(scope, 0);
                    try {
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile(pattern, java.util.regex.Pattern.DOTALL).matcher(text);
                        long index = 0;
                        while (m.find()) {
                            if (group < 0 || group > m.groupCount()) {
                                break;
                            }
                            String v = m.group(group);
                            ScriptableObject.putProperty(out, (int) index, v == null ? "" : v);
                            index++;
                        }
                    } catch (Throwable ignored) {
                    }
                    return out;
                }

                @Override
                public String getFunctionName() {
                    return "matchAll";
                }
            };
        }

        BaseFunction fnReplace() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    try {
                        return arg(args, 0).replaceAll(arg(args, 1), arg(args, 2));
                    } catch (Throwable t) {
                        return arg(args, 0);
                    }
                }

                @Override
                public String getFunctionName() {
                    return "replace";
                }
            };
        }

        BaseFunction fnLog() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    StringBuilder sb = new StringBuilder();
                    if (args != null) {
                        for (Object a : args) {
                            if (sb.length() > 0) {
                                sb.append(' ');
                            }
                            sb.append(Context.toString(a));
                        }
                    }
                    LogX.i("[脚本] " + sb);
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "log";
                }
            };
        }

        BaseFunction fnAlert() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String title = args != null && args.length > 1 ? arg(args, 0) : "脚本提示";
                    String message = args != null && args.length > 1 ? arg(args, 1) : arg(args, 0);
                    LogX.i("[脚本弹窗] " + title + " / " + message);
                    UiBridge bridge = sBridge;
                    if (bridge != null) {
                        try {
                            bridge.alert(title, message);
                            return Undefined.instance;
                        } catch (Throwable ignored) {
                        }
                    }
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "alert";
                }
            };
        }

        /** ctx.confirm(标题, 内容) → true/false，脚本线程会等用户点完 */
        BaseFunction fnConfirm() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String title = args != null && args.length > 1 ? arg(args, 0) : "请确认";
                    String message = args != null && args.length > 1 ? arg(args, 1) : arg(args, 0);
                    LogX.i("[脚本确认] " + title + " / " + message);
                    UiBridge bridge = sBridge;
                    if (bridge != null) {
                        try {
                            return bridge.confirm(title, message);
                        } catch (Throwable ignored) {
                        }
                    }
                    return Boolean.FALSE;
                }

                @Override
                public String getFunctionName() {
                    return "confirm";
                }
            };
        }

        /** ctx.prompt(标题, 内容, 默认值) → 字符串；取消返回 null */
        BaseFunction fnPrompt() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String title = args != null && args.length > 1 ? arg(args, 0) : "请输入";
                    String message = args != null && args.length > 1 ? arg(args, 1) : "";
                    String def = argRaw(args, 2) == null ? "" : arg(args, 2);
                    LogX.i("[脚本输入] " + title + " / " + message);
                    UiBridge bridge = sBridge;
                    if (bridge != null) {
                        try {
                            String v = bridge.prompt(title, message, def);
                            // 取消返回 null（脚本里就是 null），别给 undefined 混淆
                            return v;
                        } catch (Throwable ignored) {
                        }
                    }
                    return null;
                }

                @Override
                public String getFunctionName() {
                    return "prompt";
                }
            };
        }

        BaseFunction fnToast() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String message = arg(args, 0);
                    LogX.i("[脚本提示] " + message);
                    UiBridge bridge = sBridge;
                    if (bridge != null) {
                        try {
                            bridge.toast(message);
                        } catch (Throwable ignored) {
                        }
                    }
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "toast";
                }
            };
        }

        BaseFunction fnNow() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return System.currentTimeMillis();
                }

                @Override
                public String getFunctionName() {
                    return "now";
                }
            };
        }

        BaseFunction fnTime() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    long ts = System.currentTimeMillis();
                    String pattern = "yyyy-MM-dd HH:mm:ss";
                    if (args != null && args.length == 1) {
                        String a = Context.toString(args[0]);
                        if (a.matches("\\d+")) {
                            ts = Long.parseLong(a);
                        } else if (!a.isEmpty()) {
                            pattern = a;
                        }
                    } else if (args != null && args.length >= 2) {
                        ts = num(args[0]);
                        String p = Context.toString(args[1]);
                        if (!p.isEmpty()) {
                            pattern = p;
                        }
                    }
                    try {
                        return new SimpleDateFormat(pattern, Locale.CHINA).format(new Date(ts));
                    } catch (Throwable t) {
                        return String.valueOf(ts);
                    }
                }

                @Override
                public String getFunctionName() {
                    return "time";
                }
            };
        }

        BaseFunction fnRandom() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    if (args == null || args.length == 0) {
                        return Math.random();
                    }
                    int min = 0;
                    int max = (int) num(args[0]);
                    if (args.length >= 2) {
                        min = max;
                        max = (int) num(args[1]);
                    }
                    if (max <= min) {
                        return min;
                    }
                    return min + (int) (Math.random() * (max - min));
                }

                @Override
                public String getFunctionName() {
                    return "random";
                }
            };
        }

        BaseFunction fnUuid() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    return UUID.randomUUID().toString();
                }

                @Override
                public String getFunctionName() {
                    return "uuid";
                }
            };
        }

        BaseFunction fnSleep() {
            return new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    int ms = (int) Math.max(0, Math.min(MAX_SLEEP_MS, num(argRaw(args, 0))));
                    if (ms > 0) {
                        try {
                            Thread.sleep(ms);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "sleep";
                }
            };
        }

        /** ctx.store：脚本级持久化（token / cookie / 上次同步时间都能记） */
        Scriptable storeObject() {
            Scriptable o = cx.newObject(scope);
            ScriptableObject.putProperty(o, "get", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String key = arg(args, 0);
                    String fallback = args != null && args.length > 1 ? arg(args, 1) : "";
                    String value = prefs().getString(key, null);
                    return value == null ? fallback : value;
                }

                @Override
                public String getFunctionName() {
                    return "get";
                }
            });
            ScriptableObject.putProperty(o, "set", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    String key = arg(args, 0);
                    String value = arg(args, 1);
                    if (!key.isEmpty()) {
                        prefs().edit().putString(key, value).apply();
                    }
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "set";
                }
            });
            ScriptableObject.putProperty(o, "remove", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    prefs().edit().remove(arg(args, 0)).apply();
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "remove";
                }
            });
            ScriptableObject.putProperty(o, "clear", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    prefs().edit().clear().apply();
                    return Undefined.instance;
                }

                @Override
                public String getFunctionName() {
                    return "clear";
                }
            });
            ScriptableObject.putProperty(o, "all", new BaseFunction() {
                @Override
                public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
                    Map<String, String> out = new LinkedHashMap<>();
                    for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                        if (e.getValue() instanceof String) {
                            out.put(e.getKey(), (String) e.getValue());
                        }
                    }
                    return objectOf(out);
                }

                @Override
                public String getFunctionName() {
                    return "all";
                }
            });
            return o;
        }

        private android.content.SharedPreferences prefs() {
            UiBridge bridge = sBridge;
            android.content.Context ctx = bridge == null ? null : bridge.context();
            if (ctx == null) {
                ctx = sAppContext;
            }
            if (ctx == null) {
                throw new IllegalStateException("脚本存储不可用（宿主上下文还没准备好）");
            }
            String name = "vh_script_store_" + (PARAMS.get().scriptName.isEmpty()
                    ? "default" : PARAMS.get().scriptName);
            return ctx.getSharedPreferences(name, android.content.Context.MODE_PRIVATE);
        }

        // --- 网络小工具 ---

        String cookieHeader() {
            Map<String, String> jar = PARAMS.get().cookies;
            if (jar.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : jar.entrySet()) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }

        void absorbCookies(Http.Response res) {
            if (res == null || res.headers == null) {
                return;
            }
            String raw = res.headers.get("set-cookie");
            if (raw == null || raw.isEmpty()) {
                return;
            }
            for (String part : raw.split(",")) {
                String pair = part.trim();
                int semi = pair.indexOf(';');
                if (semi >= 0) {
                    pair = pair.substring(0, semi);
                }
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    PARAMS.get().cookies.put(pair.substring(0, eq).trim(),
                            pair.substring(eq + 1).trim());
                }
            }
        }
    }

    // ---------------- 工具 ----------------

    private static Map<String, String> cookiesFrom(Http.Response res) {
        Map<String, String> out = new LinkedHashMap<>();
        if (res == null || res.headers == null) {
            return out;
        }
        String raw = res.headers.get("set-cookie");
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String pair = part.trim();
            int semi = pair.indexOf(';');
            if (semi >= 0) {
                pair = pair.substring(0, semi);
            }
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return out;
    }

    private static String formEncode(Scriptable form) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Object id : form.getIds()) {
                String key = String.valueOf(id);
                Object v = form.get(key, form);
                if (v == null || Undefined.instance.equals(v)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('&');
                }
                sb.append(URLEncoder.encode(key, "UTF-8")).append('=')
                        .append(URLEncoder.encode(Context.toString(v), "UTF-8"));
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String stringify(Context cx, Scriptable scope, Object value) {
        try {
            return Context.toString(NativeJSON.stringify(cx, scope, value, null, null));
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static void putIfAbsent(Map<String, String> map, String key, String value) {
        for (String existing : map.keySet()) {
            if (existing != null && existing.equalsIgnoreCase(key)) {
                return;
            }
        }
        map.put(key, value);
    }

    private static Http.Response exec(String url, String method, Map<String, String> headers,
                                      String body, int timeoutMs) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalStateException("请求地址为空");
        }
        try {
            return Http.exec(url, method, headers, body, timeoutMs, 8 * 1024 * 1024);
        } catch (Throwable t) {
            throw new IllegalStateException("网络请求失败：" + explain(t));
        }
    }

    private static String explain(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            msg = t.getClass().getSimpleName();
        }
        String lower = msg.toLowerCase(Locale.US);
        if (lower.contains("cleartext")) {
            return "宿主禁止明文 HTTP，请把接口换成 https";
        }
        if (lower.contains("unable to resolve host") || lower.contains("unknownhost")) {
            return "域名解析失败（网络/DNS 问题）";
        }
        return msg;
    }

    private static MediaItem toItem(Scriptable row, Context cx, Scriptable scope, String kind,
                                    String sourceId, String label,
                                    boolean hasResolve, String scriptPath) {
        MediaItem item = new MediaItem();
        item.kind = kind;
        item.sourceId = sourceId;
        item.scriptPath = scriptPath;
        item.id = str(row.get("id", row));
        item.title = str(row.get("title", row));
        item.subtitle = str(row.get("subtitle", row));
        item.coverUrl = str(row.get("cover", row));
        item.mediaUrl = str(row.get("media", row));
        item.durationMs = num(row.get("duration", row));
        Object extraRaw = row.get("extra", row);
        if (extraRaw instanceof Scriptable) {
            String jsonText = stringify(cx, scope, extraRaw);
            item.extra = jsonText == null ? "" : jsonText;
        } else {
            item.extra = str(extraRaw);
        }
        if (item.title.isEmpty()) {
            item.title = item.id.isEmpty() ? label : item.id;
        }
        Map<String, String> headers = headersOf(row.get("headers", row));
        item.headers.putAll(headers);

        // 热搜榜那种「这一条其实是个搜索词」的条目：action:"search" + keyword（不给就用标题）
        String action = str(row.get("action", row));
        if ("search".equalsIgnoreCase(action) || "搜索".equals(action)) {
            String kw = str(row.get("keyword", row));
            item.searchKeyword = kw.isEmpty() ? item.title : kw;
            return item;
        }

        if (item.mediaUrl.isEmpty() && item.coverUrl.isEmpty()) {
            return item;
        }
        if ("image".equals(kind)) {
            if (item.mediaUrl.isEmpty()) {
                item.mediaUrl = item.coverUrl;
            }
            if (item.coverUrl.isEmpty()) {
                item.coverUrl = item.mediaUrl;
            }
        }
        item.resolveUrl = hasResolve ? "vhscript://" + sourceId : "";
        return item;
    }

    private static Scriptable asScriptable(Object o) {
        return o instanceof Scriptable ? (Scriptable) o : null;
    }

    private static long length(Scriptable array) {
        if (array instanceof NativeArray) {
            return ((NativeArray) array).getLength();
        }
        Object len = array.get("length", array);
        return len instanceof Number ? ((Number) len).longValue() : 0;
    }

    /** 榜单/首页函数：home 是标准名，其余是常见别名 */
    private static Function homeFunction(Scriptable scope) {
        String[] names = new String[]{"home", "feed", "rank", "recommend", "top"};
        for (String n : names) {
            Function f = function(scope, n);
            if (f != null) {
                return f;
            }
        }
        return null;
    }

    private static Function function(Scriptable scope, String name) {
        Object o = scope.get(name, scope);
        return o instanceof Function ? (Function) o : null;
    }

    private static boolean truthy(Object o) {
        if (o == null || Undefined.instance.equals(o) || o == Scriptable.NOT_FOUND) {
            return false;
        }
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        if (o instanceof Number) {
            return ((Number) o).doubleValue() != 0;
        }
        String s = Context.toString(o);
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    private static Object argRaw(Object[] args, int index) {
        return args != null && index < args.length ? args[index] : null;
    }

    private static String arg(Object[] args, int index) {
        Object o = argRaw(args, index);
        if (o == null || Undefined.instance.equals(o)) {
            return "";
        }
        return Context.toString(o);
    }

    private static String str(Object o) {
        if (o == null || Undefined.instance.equals(o) || o == Scriptable.NOT_FOUND) {
            return "";
        }
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d == Math.floor(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
        }
        String s = Context.toString(o);
        return "undefined".equals(s) || "null".equals(s) ? "" : s;
    }

    private static long num(Object o) {
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        try {
            return Long.parseLong(str(o));
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static Map<String, String> headersOf(Object o) {
        Map<String, String> out = new LinkedHashMap<>();
        Scriptable obj = asScriptable(o);
        if (obj == null) {
            return out;
        }
        for (Object id : obj.getIds()) {
            String key = String.valueOf(id);
            Object v = obj.get(key, obj);
            if (v == null || Undefined.instance.equals(v)) {
                continue;
            }
            String value = Context.toString(v);
            if (!value.isEmpty()) {
                out.put(key, value);
            }
        }
        return out;
    }

    private static File scriptFile(JSONObject provider) {
        if (provider == null) {
            throw new IllegalStateException("脚本配置为空");
        }
        String path = provider.optString("scriptPath", "");
        if (path.isEmpty()) {
            throw new IllegalStateException("脚本缺少脚本路径（重新导入一次脚本）");
        }
        File f = new File(path);
        if (!f.isFile()) {
            throw new IllegalStateException("脚本文件不见了：" + path + "（在模块 App 里重新导入）");
        }
        return f;
    }

    private static String readText(File f) throws Exception {
        if (f.length() > MAX_SCRIPT_BYTES) {
            throw new IllegalStateException("脚本过大（上限 " + (MAX_SCRIPT_BYTES / 1024) + "KB）");
        }
        InputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String trim(String url) {
        if (url == null) {
            return "";
        }
        return url.length() > 100 ? url.substring(0, 100) + "…" : url;
    }

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        String t = text.trim();
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
