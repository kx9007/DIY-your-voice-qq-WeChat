/* ============================================================
 * 脚本名称：图片模板（分组+排序+双布局）
 * 脚本作者：你的名字
 * 脚本版本：1.0.0
 * 适用类型：image
 * 搜索方法：https://picsum.photos（公开占位图源，无需 key）
 * 图标：🖼️
 * 脚本说明：图片脚本标准骨架——groups 分组 / sorts 排序 / layout 布局切换 /
 *          resolve 点图预览。演示「详细列表」和「瀑布流」两种布局。
 * ============================================================ */

// ============================================================
// 一、分组 / 分类 / 排序：返回给面板，用户点分组条会带着 ctx.group 再调一次
//     groups / sorts 的元素字段是 { id, name, count? }
//     这三组用同一个公开图源，靠 seed 区分图片，仅演示结构
// ============================================================
var GROUPS = [
  { id: "all", name: "全部", count: 9 },
  { id: "scenery", name: "风景", count: 9 },
  { id: "animal", name: "动物", count: 9 },
  { id: "abstract", name: "抽象", count: 9 }
];

var SORTS = [
  { id: "time", name: "最新" },
  { id: "hot", name: "热度" }
];

var SEEDS = {
  all:      [10, 11, 12, 13, 14, 15, 16, 17, 18],
  scenery:  [20, 21, 22, 23, 24, 25, 26, 27, 28],
  animal:   [30, 31, 32, 33, 34, 35, 36, 37, 38],
  abstract: [40, 41, 42, 43, 44, 45, 46, 47, 48]
};
var GROUP_NAMES = { all: "全部", scenery: "风景", animal: "动物", abstract: "抽象" };

function pickGroup(id) {
  if (SEEDS[id]) return id;
  return "all";
}

function buildItems(ctx) {
  var g = pickGroup(ctx.group || "all");
  var order = SEEDS[g].slice(0);
  if ((ctx.sort || "time") === "hot") order.reverse();  // 排序生效的直观演示
  var page = ctx.page || 1;
  var out = [];
  for (var i = 0; i < order.length; i++) {
    var seed = order[i] + "-" + page;
    var title = GROUP_NAMES[g] + " #" + order[i];
    out.push({
      id: seed,
      title: title,
      subtitle: (ctx.sort === "hot" ? "热度 " + (100 - i) : "最新") + " · " + g,
      // cover 用缩略图（列表里显示），media 用原图（点开预览/发送用）
      cover: "https://picsum.photos/seed/" + seed + "/400/400",
      media: "https://picsum.photos/seed/" + seed + "/1200/1200",
      headers: { "User-Agent": "Mozilla/5.0" },
      extra: { group: g, seed: seed }
    });
  }
  return out;
}

// home：没有关键词时（首页）调用。ctx.home=true
function home(ctx) {
  return pack(buildItems(ctx));
}

// search：输入关键词时调用。这里用关键词当 seed 让结果有变化
function search(ctx) {
  var kw = ctx.keyword || "";
  var out = buildItems(ctx);
  for (var i = 0; i < out.length; i++) {
    out[i].subtitle = "搜索「" + kw + "」 · " + out[i].subtitle;
  }
  return pack(out);
}

// pack：把条目 + 分组 + 排序 + 布局一起返回
// layout 支持 "list"（详细列表）/ "waterfall"（瀑布流），用户也能在面板右上手动切
function pack(items) {
  return {
    items: items,
    hasMore: false,
    groups: GROUPS,
    sorts: SORTS,
    layout: "waterfall"     // 改成 "list" 就是详细列表布局
  };
}

// 点图预览：把缩略图换成原图地址；不写也能发（会用条目的 media）
// 返回字符串或 { url, headers } 都对
function resolve(item, ctx) {
  return { url: item.media || item.cover, headers: { "User-Agent": "Mozilla/5.0" } };
}
