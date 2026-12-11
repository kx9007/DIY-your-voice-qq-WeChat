package com.kx.voicehook.net;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.widget.ImageView;

import com.kx.voicehook.LogX;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极简图片加载：内存 LRU + 固定线程池 + 采样解码。
 * 悬浮窗里封面图都很小，不需要图片框架。
 *
 * <p>1.0.110：列表封面改<b>单线程串行</b>懒加载——一次只下载一张，下完立刻上屏
 * 再开始下一张。之前 4 线程并发抢带宽，代理图床（i.pixiv.re）上每张都要几秒，
 * 进瀑布流先是一整屏全灰，等十几秒才零零散散冒几张；串行后第一张几秒内就出，
 * 之后一张接一张，每张完成立即可见。预览弹窗/头像走独立的快速池，不被列表排队。
 *
 * <p>1.0.117：串行队列加了三道闸，根治「后打开的图库封面永远不出图」：
 * <ul>
 * <li><b>按 URL 去重</b>——同一张图在队列里只排一次。瀑布流「加载更多」会整页
 * 重建所有格子，之前每重建一次就把全部封面重复入队，翻几页后队列里堆着几百个
 * 任务，后面图库的封面全被堵死（预览走快速池不受影响，所以表现为“点开秒开”）</li>
 * <li><b>队列代次</b>——{@link #flushListQueue()} 换代后，旧代任务直接作废不再下载</li>
 * <li><b>下载成功即入缓存</b>——即使发起请求的格子已被回收，同 URL 的新格子也能命中缓存</li>
 * </ul>
 */
public final class ImageLoader {

    private static final int TARGET_PX = 220;

    /** 列表封面：单线程串行，FIFO 一张张来 */
    private static final ExecutorService LIST_POOL = Executors.newSingleThreadExecutor();

    /** 预览弹窗 / 悬浮球头像：用户正盯着看的图，插队走这里 */
    private static final ExecutorService FAST_POOL = Executors.newFixedThreadPool(2);

    /** 已在串行队列排队的 URL（按 URL 去重，防止瀑布流整页重建导致重复入队） */
    private static final Set<String> PENDING =
            java.util.Collections.synchronizedSet(new HashSet<String>());

    /** 串行队列代次：瀑布流重渲染换代，旧代未执行的任务直接作废 */
    private static volatile int listGen = 0;

    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 8)) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    private ImageLoader() {
    }

    /** 列表封面：串行懒加载（一张张出） */
    public static void load(final String url, final ImageView view) {
        loadOn(LIST_POOL, url, view, true);
    }

    /** 预览弹窗等前台场景：独立快速池，不等列表队列 */
    public static void loadNow(final String url, final ImageView view) {
        loadOn(FAST_POOL, url, view, false);
    }

    /**
     * 瀑布流重渲染前调用：让旧页面排队的下载任务全部作废。
     *
     * <p>「加载更多」/ 切换图库都会整页重建格子，旧代里没执行到的任务对应的
     * View 已经不存在了，不作废就会在串行队列里空耗几秒一个，把新页面的
     * 封面全堵在后面。
     */
    public static void flushListQueue() {
        listGen++;
        PENDING.clear();
    }

    private static void loadOn(final ExecutorService pool, final String url,
            final ImageView view, final boolean serial) {
        if (view == null) {
            return;
        }
        if (url == null || url.isEmpty()) {
            view.setImageDrawable(null);
            return;
        }
        view.setTag(url);
        Bitmap cached = CACHE.get(url);
        if (cached != null && !cached.isRecycled()) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        if (serial) {
            // 同一张图队列里只排一次；已在排队的等结果即可
            if (!PENDING.add(url)) {
                return;
            }
        }
        final int gen = listGen;
        pool.execute(new Runnable() {
            @Override
            public void run() {
                if (serial && gen != listGen) {
                    // 页面已重渲染，这个任务对应的格子早被销毁了，直接作废
                    return;
                }
                Bitmap bitmap = null;
                try {
                    // 30s：i.pixiv.re 这类代理图床冷缓存时很慢，15s 常常刚好不够
                    byte[] data = Http.download(url, null, 30000, 8 * 1024 * 1024);
                    bitmap = decode(data, TARGET_PX);
                    if (bitmap == null) {
                        // decode 失败多半是拿到了非图片内容（403 页面/空 body），
                        // 保留长度方便判断是不是被服务端用小文本打回来了
                        LogX.w("图片解码失败 url=" + url + " bytes=" + (data == null ? -1 : data.length));
                    } else {
                        LogX.d("图片加载成功 " + (data == null ? 0 : data.length) + "B " + url);
                    }
                } catch (Throwable t) {
                    // 失败必须留痕：之前静默吞掉，图床抽风时只能看到一片灰无从查起
                    LogX.w("图片加载失败 url=" + url + " : " + t);
                } finally {
                    if (serial) {
                        PENDING.remove(url);
                    }
                }
                final Bitmap result = bitmap;
                if (result != null) {
                    // 先入缓存再上屏：就算发起请求的格子已被回收，
                    // 同 URL 的新格子也能直接命中，不用再下一遍
                    CACHE.put(url, result);
                }
                if (result == null) {
                    return;
                }
                view.post(new Runnable() {
                    @Override
                    public void run() {
                        if (url.equals(view.getTag())) {
                            view.setImageBitmap(result);
                        }
                    }
                });
            }
        });
    }

    /**
     * 带兜底图的加载：先把 {@code fallback} 画上，网络图下来再顶掉它。
     *
     * <p>悬浮球头像用这个 —— 断网 / 超时 / 图挂了都保持内置那张，不会变成空白圆。
     * 和上面那个方法唯一的差别就是不 {@code setImageDrawable(null)}。
     */
    public static void load(final String url, final ImageView view, final Bitmap fallback) {
        if (view == null) {
            return;
        }
        if (url == null || url.isEmpty()) {
            view.setImageBitmap(fallback);
            return;
        }
        view.setTag(url);
        Bitmap cached = CACHE.get(url);
        if (cached != null && !cached.isRecycled()) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageBitmap(fallback);
        FAST_POOL.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                try {
                    byte[] data = Http.download(url, null, 15000, 8 * 1024 * 1024);
                    bitmap = decode(data, TARGET_PX);
                } catch (Throwable ignored) {
                    // 没网 / 超时：保持 fallback
                }
                final Bitmap result = bitmap;
                if (result == null) {
                    return;
                }
                view.post(new Runnable() {
                    @Override
                    public void run() {
                        if (url.equals(view.getTag())) {
                            CACHE.put(url, result);
                            view.setImageBitmap(result);
                        }
                    }
                });
            }
        });
    }

    /** 这张图是不是已经在内存里了（用来判断要不要再发一次请求） */
    public static boolean isCached(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        Bitmap b = CACHE.get(url);
        return b != null && !b.isRecycled();
    }

    private static Bitmap decode(byte[] data, int targetPx) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        int sample = 1;
        int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxSide / sample > targetPx * 2) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        try {
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable t) {
            return null;
        }
    }
}
