/* ============================================================
 * 脚本名称：弹窗样式演示
 * 脚本作者：kx
 * 脚本版本：1.0.0
 * 适用类型：image
 * 搜索方法：本地生成，不发网络请求
 * 图标：🧪
 * 脚本说明：验证 alert / confirm / prompt 的 miuix 样式，以及 Markdown 与彩色文字渲染。
 * ============================================================ */

function home(ctx) {
  var ok = ctx.confirm("脚本想确认一下",
      "### 支持 Markdown\n"
      + "这是 **粗体**、*斜体*、`行内代码`、~~删除线~~\n\n"
      + "- 列表项一\n"
      + "- 列表项二\n\n"
      + "> 引用会带一条彩色竖线\n\n"
      + "<color=#ff3b30>红色文字</color> / <color=orange>橙色文字</color> / <font color=\"#3482ff\">蓝色文字</font>\n\n"
      + "---\n"
      + "| 字段 | 说明 |\n"
      + "|---|---|\n"
      + "| title | 条目标题 |\n"
      + "| media | 图片地址 |\n\n"
      + "点「确定」继续，点「取消」也照样出图，只是结果不同。");

  var word = ctx.prompt("起个名字", "**prompt** 会把输入的内容回传给脚本", "默认文字");

  ctx.alert("脚本拿到结果了",
      "- confirm → `" + ok + "`\n"
      + "- prompt → `" + word + "`\n\n"
      + "> 正文颜色、列表、代码块都是渲染出来的，不是纯文本。");

  var out = [];
  for (var i = 0; i < 6; i++) {
    out.push({
      id: "demo-" + i,
      title: "示例图片 " + (i + 1),
      subtitle: "confirm=" + ok + " prompt=" + word,
      cover: "https://picsum.photos/600/600?random=" + (i + 11),
      media: "https://picsum.photos/1200/1200?random=" + (i + 11)
    });
  }
  return { items: out, hasMore: false };
}

function search(ctx) {
  return home(ctx);
}
