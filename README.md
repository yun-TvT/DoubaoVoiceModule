# 豆包语音模块

### [⬇ 下载 APK（最新版 v11.0）](https://github.com/yun-TvT/DoubaoVoiceModule/releases/latest)

> 点上面链接 → `Assets` → `DoubaoTtsSaver_v11.apk`


自动保存和豆包打电话时，豆包生成的每一条语音。

## 功能

在豆包（`com.larus.nova`）语音通话过程中，把豆包说出的每一段语音自动抓取并逐段保存到本地，
方便事后回听、留存或转发。纯 Hook 方案，只录豆包的声音，不包含麦克风输入，不干扰正常通话。

## 特点

- 逐段保存：豆包每说完一段，就落一个文件，不做长时间连续录制
- 只录对方：只捕获豆包生成的 TTS 语音，不含麦克风/自己说话的声音
- 无感运行：通话中后台自动完成，不需要手动点录制
- 零权限：不申请任何 Android 权限，不联网，不上传任何数据

## ⚠️ 版本兼容性

**本模块依赖豆包内部的类名与方法名，豆包更新后可能失效（静默失效，不报错）。**

| 豆包版本 | 模块版本 | 状态 |
| --- | --- | --- |
| < 15.9.0 | v11 | 可用 |
| **15.9.0+** | **v12** | **可用（当前版本）** |

如果换了豆包版本后不出文件，检查 `/sdcard/Download/DoubaoTTS_debug.log`：

- 无 `=== v12 注入 ===` → 模块没被 LSPosed 加载
- 有注入但无 `包特征` → 音频通道又变了，需要重新适配
- 有 `警告：挂钩后 30 秒未收到任何音频包` → 同上

## 安装

1. 设备需要已 Root，并安装 LSPosed / EdXposed 等 Xposed 框架
2. 安装 `DoubaoTtsSaver_v12.apk`
3. 在 LSPosed 中启用本模块，作用域勾选 **豆包（com.larus.nova）**
4. 强制停止豆包，再重新打开，正常发起一次语音通话即可

> 未 Root 或未启用 Xposed 时模块不会生效。  
> Android 11+ 建议授予「所有文件访问」权限，否则可能无法写入 Download 目录。

## 输出

```
/sdcard/Download/DoubaoTTS/
├── 001_HHMMSS.wav
├── 002_HHMMSS.wav
└── ...
```

- 格式：WAV / 24000 Hz / 单声道 / 16 bit
- 命名规则：`序号_时:分:秒.wav`
- 一段 = 豆包的一次完整播放任务（一次打招呼、一整首歌分别是一个文件）

## 实现说明

### v12（适配豆包 15.9.0）

豆包 15.9.0 把旧音频类 `com.larus.audio.call.play.e` 整体掏空 —— 方法还在但全为空实现，
导致 v11 的 Hook 能挂上却永远收不到数据（静默失效）。

v12 改用新的播放器回调类：

```
com.larus.audio.call.play.AVInnerPlayerAdapter$linkPlayerCallback$1
    d([B, Z)   afterPostProcess   后处理音频  ← 主通道，录制此路
    i([B, Z)   beforePostProcess  后处理前     ← 仅计数
    b(Z)       onStart            开新段
    k(ZZ)      onStop             收段
```

`Z` 参数为 `isOuter`，与句子边界无关。

### v11 及之前（豆包 < 15.9.0）

Hook `com.larus.audio.call.play.e` 的 `g([B)`，配合 `onPlayComplete()` 切句。

关键发现：豆包对每个音频包重复下发 9 次（`UDDDDDDDD` 周期），逐字节去重后速率才吻合
`447805 B/s ÷ 9 = 49756 B/s ≈ 24000Hz × 2B`。不去重会导致语速慢 9 倍并伴有梳状滤波杂音。

## 源码结构

```
source/
├── app/src/main/AndroidManifest.xml      # 模块声明（Xposed 元数据、作用域）
├── app/src/main/java/com/operit/ttssaver/
│   ├── DoubaoHook.java                   # 入口，Hook 豆包语音 SDK，捕获 TTS 数据
│   ├── WavWriter.java                    # PCM 数据逐段写成 WAV
│   ├── MainActivity.java                 # 模块说明界面
│   └── L.java                            # 日志工具
├── app/src/main/res/values/xposed_scope.xml  # 作用域：com.larus.nova
├── libs/jump3r.jar                       # MP3 编解码
└── libs/xposed-api.jar                   # Xposed API
```

- Xposed 入口类：`com.operit.ttssaver.DoubaoHook`
- 作用域包名：`com.larus.nova`
- 输出：逐段 WAV 音频文件

## 构建

```bash
# 编译
javac -source 8 -target 8 \
  -bootclasspath $ANDROID_SDK/platforms/android-34/android.jar \
  -cp libs/xposed-api.jar \
  -d build/classes $(find app/src/main/java -name '*.java')

# dex
d8 --min-api 21 --output build/dex $(find build/classes -name '*.class')

# 打包（注意必须有 uses-sdk，否则 targetSdk=0 会被拒绝安装）
aapt package -f -M app/src/main/AndroidManifest.xml \
  -S app/src/main/res -A assets \
  -I $ANDROID_SDK/platforms/android-34/android.jar \
  -F build/base.apk

# 加 dex + 对齐 + 签名
cd build/dex && zip -q ../base.apk classes.dex && cd ..
zipalign -f 4 base.apk unsigned.apk
apksigner sign --ks debug.keystore --out DoubaoTtsSaver_v12.apk unsigned.apk
```

## 校验

```
文件    DoubaoTtsSaver_v12.apk
大小    140,159 字节
MD5     2ddfcad1011d4e70fecda4e8e79d87d3
SHA-256 e243a902bf518304131f13f15c397968130a3236b8e94271277063fac300efc2
```

## 更新日志

### v12 (2026-12-03)
- 适配豆包 15.9.0 新的 `AVInnerPlayerAdapter` 音频通道
- 加入包特征诊断日志（前 30 个包的长度与头字节）
- 加入「挂钩后 30 秒无数据」警告，便于快速定位失效
- 修复 Manifest 缺少 `uses-sdk` 导致 targetSdkVersion=0、无法覆盖安装的问题

### v11 (2026-11-01)
- 移除 AudioPlaybackCapture 内录方案，改为纯 Hook
- 清空全部权限声明
- 添加应用图标

### v10
- 修复重复包问题（逐字节去重）
- 采样率修正为 24000 Hz 单声道
- 使用豆包原生 `onPlayComplete()` 切句

## 免责声明

仅供个人学习与自用（保存自己与豆包的通话语音）。请勿用于传播他人语音或任何侵权用途。
