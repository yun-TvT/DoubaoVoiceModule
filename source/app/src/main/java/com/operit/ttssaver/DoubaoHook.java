package com.operit.ttssaver;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * DoubaoHook v12 —— 适配豆包 15.9.0 的新音频通道。
 *
 * ===== 为什么 v11 失效了 =====
 *
 * 豆包 15.9.0 把 com.larus.audio.call.play.e 整个类掏空了：
 *
 *     public void e(byte[] audio) { }              // 空实现
 *     public void h(byte[] audio) { }              // 空实现
 *     public void g(TtsPlayEndType t) { }          // 空实现
 *     public void onPlayComplete() { }             // 空实现
 *
 * 方法还在，所以 v11 的 hook 能成功挂上（日志显示“挂钩成功”），
 * 但它们永远不会被调用，所以一个字节都收不到 —— 静默失效。
 *
 * ===== 新的音频通道 =====
 *
 * 反编译 15.9.0 后找到真正干活的类：
 *
 *     com.larus.audio.call.play.AVInnerPlayerAdapter$linkPlayerCallback$1
 *         i([B, Z)   -> beforePostProcess   后处理前音频
 *         d([B, Z)   -> afterPostProcess    后处理后音频 ← 取这个
 *         b(Z)       -> onStart             开始播放
 *         k(ZZ)      -> onStop              停止播放
 *         onPause() / onResume()
 *
 * boolean 参数名是 isOuter，与句子边界无关，不参与切句。
 *
 * ===== 本版策略 =====
 * 1. 主钩子：d([B,Z)  拿后处理音频
 * 2. 副钩子：i([B,Z)  只计数，用于对比排查
 * 3. 句子边界：b(Z)/onStart 开段，k(ZZ)/onStop 收段
 * 4. 兜底：3 秒无新包强制收尾
 * 5. 逐字节去重（15.9.0 仍保留重复包现象）
 * 6. 30 秒没收到任何包 -> 写警告日志，便于下次快速定位
 */
public class DoubaoHook implements IXposedHookLoadPackage {

    private static final String PKG = "com.larus.nova";

    /** 新通道：播放器回调内部类 */
    private static final String CLS_CB =
            "com.larus.audio.call.play.AVInnerPlayerAdapter$linkPlayerCallback$1";
    /** 旧通道：15.9.0 已掏空，保留作为低版本兼容 */
    private static final String CLS_OLD = "com.larus.audio.call.play.e";

    private static final int SAMPLE_RATE = 24000;
    private static final int CHANNELS = 1;
    private static final long IDLE_CLOSE_MS = 3000;
    private static final long NO_DATA_WARN_MS = 30000;

    private static volatile boolean inited = false;
    private static volatile File outDir;
    private static volatile File logFile;

    private static WavWriter current = null;
    private static File currentFile = null;
    private static byte[] lastWritten = null;
    private static long lastWriteTs = 0;
    private static int segNo = 0;
    private static long segSamples = 0;

    private static long pktMain = 0, pktAlt = 0, dropped = 0, written = 0;
    private static long hookTs = 0;

    // ---------------- 日志 ----------------
    private static synchronized void log(String msg) {
        L.i(msg);
        try {
            if (logFile == null) {
                logFile = new File("/sdcard/Download/DoubaoTTS_debug.log");
            }
            String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
            FileWriter fw = new FileWriter(logFile, true);
            fw.write(ts + "  " + msg + "\n");
            fw.close();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 写入 ----------------
    private static synchronized void openSegment() {
        if (current != null) return;
        try {
            segNo++;
            String name = String.format(Locale.US, "%03d_%s.wav", segNo,
                    new SimpleDateFormat("HHmmss", Locale.US).format(new Date()));
            currentFile = new File(outDir, name);
            current = new WavWriter(currentFile, SAMPLE_RATE, CHANNELS);
            current.open();
            lastWritten = null;
            segSamples = 0;
            log("开段 " + name);
        } catch (Throwable t) {
            log("开段失败 " + t);
            current = null;
        }
    }

    private static synchronized void closeSegment(String why) {
        if (current == null) return;
        try {
            int ms = current.getDurationMs();
            current.finish();
            log("收段 " + (currentFile == null ? "?" : currentFile.getName())
                    + " " + ms + "ms (" + why + ")");
        } catch (Throwable t) {
            log("收段失败 " + t);
        }
        current = null;
        currentFile = null;
        lastWritten = null;
        segSamples = 0;
    }

    /** 主写入：去重 + 写盘。跑在豆包音频线程，只做内存比较和写文件。 */
    private static long probeCount = 0;

    /** 打印前 30 个包的长度和头字节，用于判定编码格式 */
    private static void probe(byte[] b, String tag) {
        if (probeCount >= 30) return;
        probeCount++;
        StringBuilder sb = new StringBuilder();
        int n = Math.min(12, b.length);
        for (int i = 0; i < n; i++) {
            sb.append(String.format(Locale.US, "%02X ", b[i]));
        }
        log("包特征 #" + probeCount + " [" + tag + "] len=" + b.length + " head=" + sb);
    }

    private static synchronized void feed(byte[] b, String tag) {
        if (b == null || b.length == 0) return;
        lastWriteTs = System.currentTimeMillis();
        probe(b, tag);

        // 逐字节去重：与上一个“已写入”的包比较，相同则丢弃
        if (lastWritten != null && lastWritten.length == b.length
                && Arrays.equals(lastWritten, b)) {
            dropped++;
            return;
        }

        if (current == null) openSegment();
        if (current == null) return;

        try {
            current.write(b);
            written++;
            segSamples += b.length / 2;
            if (lastWritten == null || lastWritten.length != b.length) {
                lastWritten = new byte[b.length];
            }
            System.arraycopy(b, 0, lastWritten, 0, b.length);
        } catch (Throwable t) {
            log("写入失败 " + t);
        }
    }

    // ---------------- 看门狗 ----------------
    private static void startWatchdog() {
        Thread th = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(1000);
                    } catch (Throwable ignored) {
                    }
                    try {
                        long now = System.currentTimeMillis();
                        if (current != null && lastWriteTs > 0
                                && now - lastWriteTs > IDLE_CLOSE_MS) {
                            closeSegment("静默超时");
                        }
                        // 挂上后 30 秒仍无任何包 -> 警告一次
                        if (hookTs > 0 && pktMain == 0 && pktAlt == 0
                                && now - hookTs > NO_DATA_WARN_MS
                                && now - hookTs < NO_DATA_WARN_MS + 2000) {
                            log("警告：挂钩后 30 秒未收到任何音频包，豆包可能又改版了");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        th.setDaemon(true);
        th.start();
        log("看门狗已启动");
    }

    // ---------------- Hook ----------------
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;
        synchronized (DoubaoHook.class) {
            if (inited) return;
            inited = true;
        }
        hookTs = System.currentTimeMillis();
        log("=== v12 注入 pid=" + android.os.Process.myPid() + " ===");

        // 输出目录
        String[] cands = {"/sdcard/Download/DoubaoTTS", "/sdcard/DoubaoTTS"};
        for (String path : cands) {
            File d = new File(path);
            if (!d.exists() && !d.mkdirs()) continue;
            try {
                File probe = new File(d, ".probe");
                FileWriter fw = new FileWriter(probe, false);
                fw.write("ok");
                fw.close();
                probe.delete();
                outDir = d;
                break;
            } catch (Throwable ignored) {
            }
        }
        if (outDir == null) outDir = new File("/sdcard/Download/DoubaoTTS");
        log("输出目录 " + outDir.getAbsolutePath()
                + " 参数 " + SAMPLE_RATE + "Hz/" + CHANNELS + "ch");

        hookNew(lp);
        hookOld(lp);
        startWatchdog();
    }

    /** 新通道（15.9.0+） */
    private void hookNew(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c;
        try {
            c = XposedHelpers.findClass(CLS_CB, lp.classLoader);
        } catch (Throwable t) {
            log("找不到新通道 " + CLS_CB + ": " + t);
            return;
        }

        // 主：afterPostProcess 音频
        try {
            XposedHelpers.findAndHookMethod(c, "d", byte[].class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            byte[] b = (byte[]) p.args[0];
                            pktMain++;
                            feed(b, "d");
                        }
                    });
            log("  挂钩 d([B,Z) 主通道 afterPostProcess");
        } catch (Throwable t) {
            log("  挂 d 失败 " + t);
        }

        // 副：beforePostProcess 只计数
        try {
            XposedHelpers.findAndHookMethod(c, "i", byte[].class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            pktAlt++;
                        }
                    });
            log("  挂钩 i([B,Z) 副通道 beforePostProcess（仅计数）");
        } catch (Throwable t) {
            log("  挂 i 失败 " + t);
        }

        // 句子开始
        try {
            XposedHelpers.findAndHookMethod(c, "b", boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            closeSegment("onStart 新句");
                        }
                    });
            log("  挂钩 b(Z) onStart");
        } catch (Throwable t) {
            log("  挂 b 失败 " + t);
        }

        // 句子结束
        try {
            XposedHelpers.findAndHookMethod(c, "k", boolean.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            closeSegment("onStop");
                        }
                    });
            log("  挂钩 k(ZZ) onStop");
        } catch (Throwable t) {
            log("  挂 k 失败 " + t);
        }
    }

    /** 旧通道（<15.9.0 兼容，新版本上是空方法不会触发） */
    private void hookOld(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c;
        try {
            c = XposedHelpers.findClass(CLS_OLD, lp.classLoader);
        } catch (Throwable t) {
            log("旧通道不存在，跳过");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(c, "e", byte[].class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    byte[] b = (byte[]) p.args[0];
                    if (pktMain == 0) feed(b, "e-old");
                }
            });
            log("  挂钩旧通道 e([B) 兼容");
        } catch (Throwable t) {
            log("  挂旧通道失败 " + t);
        }
    }
}
