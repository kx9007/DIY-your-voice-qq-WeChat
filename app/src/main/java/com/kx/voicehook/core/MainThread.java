package com.kx.voicehook.core;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 反射调用宿主内部方法基本都必须在主线程执行（微信/QQ 的网络与数据库逻辑有线程校验），
 * 这里提供一个同步切主线程的小工具。
 */
public final class MainThread {

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());

    private MainThread() {
    }

    public static void post(Runnable r) {
        HANDLER.post(r);
    }

    public static void postDelayed(Runnable r, long delayMs) {
        HANDLER.postDelayed(r, delayMs);
    }

    public static boolean isMain() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    public interface Body<T> {
        T run() throws Throwable;
    }

    /**
     * 同步执行：已在主线程则直接跑，否则投递并等待（默认 6 秒）。
     */
    public static <T> T run(Body<T> body) {
        return run(body, 6000L);
    }

    public static <T> T run(Body<T> body, long timeoutMs) {
        if (isMain()) {
            try {
                return body.run();
            } catch (Throwable t) {
                return null;
            }
        }
        final AtomicReference<T> result = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    result.set(body.run());
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }
}
