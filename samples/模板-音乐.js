/* ============================================================
 * 脚本名称：音乐模板（点我看写法）
 * 脚本作者：你的名字
 * 脚本版本：1.0.0
 * 适用类型：music
 * 搜索方法：https://picsum.photos（占位数据源，仅演示结构）
 * 图标：🎵
 * 脚本说明：音乐脚本的标准骨架——home/search 出列表、qualities 声明音质、
 *          resolve 按音质点解析真实地址。把示例里的 API 换成你自己的即可。
 * ============================================================ */

// ============================================================
// 一、改这里就够了：换成你自己的接口地址
//     下面用的是公开占位服务，目的是让模板"导入即可看到一页列表"，
//     而不是真的音乐接口。真实接口通常在 URL 里带 key / 签名，
//     用 ctx.request 发请求，别把密钥写进公开仓库。
// ============================================================
var API_HOME = "https://picsum.photos/v2/list?page=1&limit=8";
var API_SEARCH = "https://picsum.photos/v2/list?page=1&limit=8";
var API_PLAY = "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3";
var UA = "Mozilla/5.0";

// 把接口返回的一条记录转成悬浮窗列表条目。
// 条目字段：id 唯一 / title 标题 / subtitle 副标题 / cover 封面 /
//           media 播放或图片直链 / duration 时长(毫秒) / headers 请求头 / extra 自定义数据
// media 和 cover 至少有一个非空，否则条目会被丢弃。
function toItem(row, index) {
  return {
    id: String(row.id != null ? row.id : ("row-" + index)),
    title: (row.author || "示例歌曲") + " - " + String(index + 1),
    subtitle: "第 " + (index + 1) + " 首 · 点我试听（模板数据）",
    cover: row.download_url || "",
    // 音乐脚本常见两种写法：
    //   A) media 直接给可播放地址（一步式，点条目即播）—— 本模板用这种
    //   B) media 留空，另写 resolve(item, ctx) 在点条目时才算地址（见下方 resolve 注释）
    media: API_PLAY,
    duration: 180000,
    headers: { "User-Agent": UA },
    extra: { seed: row.id }
  };
}

// 首页/榜单：ctx.home=true 且搜索框为空时调用；没有 search 时兜底也走这里。
// ctx.page 从 1 起，ctx.limit 是每页条数（默认 20）。
function home(ctx) {
  var url = API_HOME.replace("page=1", "page=" + ctx.page)
                    .replace("limit=8", "limit=" + ctx.limit);
  var res = ctx.request(url, { headers: { "User-Agent": UA }, timeoutMs: 15000 });
  if (!res.ok) {
    ctx.toast("榜单请求失败：" + res.status);
    return { items: [], hasMore: false };
  }
  var list = ctx.parse(res.body) || [];
  var out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i], i));
  // hasMore 决定能否上拉下一页；接口不支持分页就固定 false
  return { items: out, hasMore: list.length >= ctx.limit };
}

// 搜索：用户输入关键词时调用，ctx.keyword 是输入内容。
function search(ctx) {
  var url = API_SEARCH + "&kw=" + ctx.encode(ctx.keyword);
  var res = ctx.request(url, { headers: { "User-Agent": UA }, timeoutMs: 15000 });
  if (!res.ok) return { items: [], hasMore: false };
  var list = ctx.parse(res.body) || [], out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i], i));
  return { items: out, hasMore: list.length >= ctx.limit };
}

// 下载音质档位：用户点「下载」时弹这个列表，顺序从高到低。
// 返回值两种写法都对：[["值","显示名"], ...] 或 [{value:"值", label:"显示名"}, ...]
// 不写这个函数，下载按钮就退化为直接下载 media。
function qualities() {
  return [
    { value: "flac", label: "无损 FLAC" },
    { value: "exhigh", label: "320k 高品" },
    { value: "standard", label: "128k 标准" }
  ];
}

// 按用户选的音质解析真实播放/下载地址。
// 第三参 quality 就是 qualities() 里的 value；试听时传 null（此时走无音质解析）。
// 若你的 B) 写法：toItem 里 media 留空，就在这里根据 item.id + quality 现算地址。
// 注意：Rhino 里数组越界返回 UniqueTag.NOT_FOUND，判断空要用
//       if (!url || url === undefined) 而不是只看 null。
function resolve(item, ctx, quality) {
  var q = quality || "standard";
  // 真实项目里通常这样拼：
  //   var j = ctx.parse(ctx.get("https://api.example.com/url?id=" + item.id + "&type=" + q));
  //   return { url: j.data.url, headers: { Referer: "https://music.example.com/" } };
  return { url: item.media || API_PLAY, headers: { "User-Agent": UA, "X-Quality": q } };
}
