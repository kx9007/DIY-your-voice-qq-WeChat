/* ============================================================
 * 脚本名称：通用骨架（从这个开始改）
 * 脚本作者：你的名字
 * 脚本版本：1.0.0
 * 适用类型：image       // 改成 music 就是音乐脚本
 * 搜索方法：GET https://你的接口/?q={keyword}&page={page}
 * 图标：📦
 * 脚本说明：最小可运行的脚本骨架。四个入口函数都是可选的，至少写一个能出条目。
 *          复制本文件改名即可开始；每行都有注释告诉你改哪里。
 * ============================================================ */

// ① 常量区：接口地址、请求头都放这里，方便一处修改
var API = "https://picsum.photos/v2/list";   // ← 换成你的接口
var HEADERS = { "User-Agent": "Mozilla/5.0" };

// ② 入口函数（可选，至少有一个能产出条目）：
//    home(ctx)                 首页/榜单，ctx.home=true 且搜索框为空时调用
//    search(ctx)               用户输入关键词时调用
//    qualities()               音乐脚本：声明下载音质档位
//    resolve(item,ctx,quality) 点条目时现算真实地址（带音质第三参）
//
// ctx 常用字段：
//    ctx.keyword  搜索词       ctx.home   是否首页模式
//    ctx.page     页码(从1起)  ctx.limit  每页条数(默认20)
//    ctx.kind     music/image  ctx.group  当前分组id  ctx.sort 当前排序id
//
// ctx 常用方法：
//    网络：ctx.get(url,headers) / ctx.post(...) / ctx.getJson / ctx.postJson
//          ctx.request(url, {method,headers,body,json,form,timeoutMs,cookies})
//    解析：ctx.parse(text) / ctx.stringify(obj)
//    编解码：ctx.encode / ctx.decode / ctx.b64 / ctx.b64d
//    哈希：ctx.md5 / ctx.sha1 / ctx.sha256 / ctx.hmacSha256(key,data)
//    文本：ctx.match / ctx.matchAll / ctx.replace
//    提示：ctx.toast / ctx.alert / ctx.confirm / ctx.prompt / ctx.log
//    存储：ctx.store.get(key,def) / ctx.store.set(key,value)
//    其他：ctx.now / ctx.time(fmt) / ctx.random / ctx.uuid / ctx.sleep(ms)

// ③ 把接口的一条数据转成列表条目
//    必填字段：id(唯一) + title，media / cover 至少一个非空（否则条目被丢弃）
function toItem(raw, i) {
  return {
    id: String(raw.id),
    title: raw.author || ("条目 " + i),
    subtitle: "副标题 / 作者 / 时长",
    cover: raw.download_url || "",   // 缩略图
    media: raw.download_url || "",   // 播放/原图地址；留空则在 resolve 里现算
    duration: 0,                     // 音乐填毫秒，图片留 0
    headers: HEADERS,                // 需要 Referer 的接口在这里带
    extra: {}                        // 自定义数据，resolve 里能读回 item.extra
  };
}

// ④ 首页：没有关键词时的内容（榜单/推荐）
function home(ctx) {
  var url = API + "?page=" + ctx.page + "&limit=" + ctx.limit;
  var res = ctx.request(url, { headers: HEADERS, timeoutMs: 15000 });
  if (!res.ok) {
    ctx.toast("请求失败 " + res.status);
    return { items: [], hasMore: false };
  }
  var list = ctx.parse(res.body) || [], out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i], i));
  return { items: out, hasMore: list.length >= ctx.limit };
}

// ⑤ 搜索：用户输入的关键词在 ctx.keyword
function search(ctx) {
  var url = API + "?q=" + ctx.encode(ctx.keyword) + "&page=" + ctx.page;
  var res = ctx.request(url, { headers: HEADERS, timeoutMs: 15000 });
  if (!res.ok) return { items: [], hasMore: false };
  var list = ctx.parse(res.body) || [], out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i], i));
  return { items: out, hasMore: list.length >= ctx.limit };
}

// ⑥ 点条目时现算地址（可选）。不写就直接用条目的 media。
//    音乐下载会传第三参 quality；试听传 null。
function resolve(item, ctx, quality) {
  // var j = ctx.parse(ctx.get("https://api/url?id=" + item.id));
  // return { url: j.url, headers: { Referer: "https://site/" } };
  return { url: item.media, headers: item.headers };
}

// ============================================================
// 语法限制（Rhino ES5）：用 var / function，不要用 let / const /
// 箭头函数 / import；不能 new Java 类。改完在模块 App 脚本页刷新即可，
// 不用重发 APK。排错：adb logcat -s VoiceHook
// ============================================================
