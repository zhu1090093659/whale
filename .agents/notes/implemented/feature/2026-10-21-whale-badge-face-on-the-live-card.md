# Agent Note: 实况卡的品牌字形换成角色头像

Status: implemented

## Problem

实况卡（岛紧凑前槽 17pt、岛展开前区 17pt、锁屏卡 16pt）上一轮画的是自绘鲸鱼剪影
（[whale-mark-drawn-not-symbol](2026-10-21-whale-mark-drawn-not-symbol.md)）。那个形状解决的是
"符号不像品牌"：`water.waves` 读成三道波纹。它解决不了另一半——剪影说的是"这是个鲸鱼 App"，
而这个 App 的身份是一位角色：App 图标里那只蓝发鲸鱼女仆。实况卡是一个人不下拉、不打开就看到
的唯一品牌面积，它该给的是那张脸。

第二个问题是 17pt 的物理上限：17pt 在 3x 屏上是 51 像素。整个立绘缩到 51px 只能得到一块蓝；
要在这 51px 里留下可读特征，唯一做法是只留脸。

## Decision

**六件事。**

1. **三处换成头像，两处留剪影，分界是一个尺寸。** 岛紧凑前槽 17pt、岛展开前区 17pt、锁屏卡
   16pt 画 `WhaleBadgeIcon`（角色脸部圆裁）；最小岛 14pt 与锁屏圆形配件 13pt 继续画
   `WhaleMark`（剪影）。理由是可读性随尺寸断崖：16pt 时 480px 的裁切落到 48px 还能看清眼睛，
   14pt 只剩 42px，脸会退化成一块带两个暗点的蓝——那个尺寸上剪影反而更说得清"哪个 App"。
   两个标记都占同一个 `points` 见方的字形框，所以换标记不动槽宽、不动行布局。

2. **裁切与缩放离线做完，入库的是像素。** `Remote/Widgets/Assets.xcassets/WhaleBadge.imageset`
   里是 17/34/51 像素三档（1x/2x/3x）。
   - **为什么不运行时裁。** 在 1024² 的图上 `clipped()` 一个圆，等于每次时间线渲染都解码
     1024² 再缩到 51²；Widget extension 的内存预算是几十 MB 量级，这种解码是白付的。
   - **为什么 51px 够。** 3x 档正好等于 17pt 在 3x 屏上的 51px，常见情况下一个源像素对一个设备
     像素；16pt 要 48px，系统把 51px 缩 0.94，低于能看出重采样的阈值。更大的 @3x（102/153）
     能换来的只是"以后可能用到更大尺寸"，而现在没有那个尺寸，白占扩展体积。

3. **圆在 SwiftUI 里裁，PNG 保持方形不透明。** `Image(...).resizable().scaledToFill().frame(...)
   .clipShape(.circle)`。预先抠成圆形 PNG 会让边缘带一圈半透明灰边（黑胶囊上就是一圈脏边），
   而且圆边得由资源自己抗锯齿，做不到系统裁剪那种质量。测试里有一条专门盯这个：asset 的 PNG
   颜色类型必须是 2（真彩、无 alpha），谁把它换成带 alpha 的圆图，测试就红。

4. **裁切参数是仓库里的一个值，不是记录里的一句话。** `WhaleBadge.faceCropInSource`
   （RemoteKit）是归一化到 1024 源图边长的 CGRect；生成脚本从这个 Swift 文件里把矩形读出来再裁，
   所以"入库的像素"和"写下的参数"不可能走散。测试盯住它是正方形、落在源图内、边长在
   0.3…0.8 之间（是脸，不是一缕头发）。

5. **不改 project.yml。** `WhaleWidgets` 的 `sources` 是 `- path: Widgets`，XcodeGen 会把
   新增的 `Widgets/Assets.xcassets` 当资源收进去。证据两条：重新 `xcodegen generate` 之后
   `project.pbxproj` 只多 12 行（一个 PBXFileReference、一个 WhaleWidgets 的 Resources 阶段、
   一个 group child，没有别的漂移）；构建产物
   `Whale.app/PlugIns/WhaleWidgets.appex/Assets.car` 里 `strings` 能找到 `WhaleBadge` 与
   `WhaleBadge51@3x.png`。

6. **不加描边、不加光晕。** 真机上这枚头像坐在纯黑胶囊里，头发与皮肤的边界自己就把圆立住了
   （见两轮 10 倍放大图），加一圈 1px 环只会在 51px 的圆里制造第二道边。要求里写了"要加先给
   证据"，两轮截图没有给出需要描边的证据，所以默认不加。

## 裁切参数与生成脚本

**参数**：源图 `Remote/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png`（1024×1024），
裁切矩形 `(280, 320)` 起、边长 `440` 像素，即归一化 `x 0.273438, y 0.3125, w 0.429688,
h 0.429688`；缩放 `17 / 34 / 51`（1x/2x/3x），LANCZOS，输出 RGB PNG（无 alpha）。

**两轮怎么定的**：第一轮是 480px（`0.46875`）同中心。真机 10 倍放大图看得很清楚：脸读得出，
但五官只占圆盘约六成——裁切框还带着头顶一缕头发和下巴下的衣领。第二轮收到 440px，眼睛放大约
9%，两只眼的外角到圆边仍有余量，衣领留一行（那是 51px 下唯一还活着的服装信息）。再收到 420px
在离线对比里眼睛已经贴边、圆开始切眼角，放弃。

**脚本**（放在记录里而不是 `scripts/`：这是只跑一次的资源生成，不是每次构建都跑的阀门）：

```python
#!/usr/bin/env python3
"""Cut the whale maid's face out of the app icon and write the widget imageset.

The crop is not chosen here: it is read out of RemoteKit's WhaleBadge.faceCropInSource, so the
rect committed in Swift and the pixels committed in the catalog cannot drift apart.

    python3 make-whale-badge.py            # from the repository root
"""
import json
import pathlib
import re
import sys

from PIL import Image

REPO = pathlib.Path.cwd()
SOURCE = REPO / "Remote/App/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"
SPEC = REPO / "Remote/Sources/RemoteKit/WhaleBadge.swift"
CATALOG = REPO / "Remote/Widgets/Assets.xcassets"
IMAGESET = CATALOG / "WhaleBadge.imageset"

SCALES = {"1x": 17, "2x": 34, "3x": 51}


def face_crop():
    text = SPEC.read_text(encoding="utf-8")
    found = re.search(
        r"faceCropInSource = CGRect\(\s*x: ([\d.]+), y: ([\d.]+), width: ([\d.]+), height: ([\d.]+)\)",
        text)
    if not found:
        sys.exit("no faceCropInSource in " + str(SPEC))
    x, y, w, h = (float(v) for v in found.groups())
    if abs(w - h) > 1e-6:
        sys.exit("the face crop must be square, got %sx%s" % (w, h))
    return x, y, w, h


def main():
    x, y, w, h = face_crop()
    source = Image.open(SOURCE).convert("RGB")
    side = source.width
    if source.width != source.height:
        sys.exit("the app icon is not square")

    box = (round(x * side), round(y * side), round((x + w) * side), round((y + h) * side))
    face = source.crop(box)

    IMAGESET.mkdir(parents=True, exist_ok=True)
    CATALOG.joinpath("Contents.json").write_text(
        json.dumps({"info": {"author": "xcode", "version": 1}}, indent=2) + "\n", encoding="utf-8")

    images = []
    for scale, pixels in SCALES.items():
        name = "WhaleBadge%d.png" % pixels if scale == "1x" else "WhaleBadge%d@%s.png" % (pixels, scale)
        face.resize((pixels, pixels), Image.LANCZOS).save(IMAGESET / name, format="PNG", optimize=True)
        images.append({"filename": name, "idiom": "universal", "scale": scale})

    IMAGESET.joinpath("Contents.json").write_text(
        json.dumps({"images": images, "info": {"author": "xcode", "version": 1}}, indent=2) + "\n",
        encoding="utf-8")


if __name__ == "__main__":
    main()
```

## 17pt 可读性这条证据

两轮都是同一条真机循环（build、install、launch、切 `com.apple.Preferences`、截图），把岛紧凑
前槽那块按 `x 110-260 / y 40-160` 裁出来放大 10 倍自己看：

- **第一轮**（480px 裁切）：能看出是一张脸——两只带高光的蓝眼睛、蓝发、腮红与嘴、下巴下一道
  衣领。不是一块蓝。
- **第二轮**（440px 裁切）：同一张脸，五官更满，眼睛的外角到圆边仍有余量，衣领仍在。

判断依据写实一点：51px 的圆里，每只眼睛约 11px 宽，眼白与虹膜的分界、以及两点高光都还在；
发色是深蓝、皮肤是浅米色，两者在黑胶囊上的对比足够把"脸的轮廓"读出来。相比之下上一版的剪影
在同一位置只有一个钝头一根尾巴。放大图路径见回报正文（证据不入仓，与本目录规则一致）。

## Alternatives considered

**整个立绘直接缩到 51px。** 落选：1024/51 ≈ 20，每个屏幕像素平均掉二十个源像素，得到的是一块
蓝；而且角色最有辨识度的眼睛会被平均成两个灰点。

**运行时用 `clipped()` 从 1024² 裁。** 落选：每次渲染解码 1024²，扩展内存白付；同一个像素在
构建时算一次就够了。

**把圆预先抠进 PNG。** 落选：边缘会带 alpha 灰边，黑胶囊上就是一圈脏边；系统裁剪的抗锯齿更好。

**头像外面加 1px 环。** 落选（本轮）：两轮真机截图里，头发与皮肤的边界已经把圆立住了；在一枚
51px 的圆里再画一圈边只会让脸更小。要加也得先有"看不清边界"的截图当证据，现在没有。

**14pt 最小岛也换成头像。** 落选：42px 的脸会退化成带两个暗点的色块；最小岛只有一个字形的位置，
剪影在那个尺寸还说得清"哪个 App"。

**给一张更大的 @3x（102 或 153 像素）让系统缩放。** 落选：现在没有超过 17pt 的用法；更大的
源图只是让扩展多背几十 KB，还得付一次系统重采样。

## Consequences

- 同一张实况卡上有两个品牌标记：16pt 及以上是脸，14pt 是剪影；锁屏圆形配件 13pt 仍是剪影。
  一条规则（尺寸）管两个标记，不是两套审美。
- RemoteKit 里多了一个 `Image` 名字（`WhaleBadge.assetName`），而资源归 Widget 扩展的 catalog。
  `Image(name)` 走 `Bundle.main`，在扩展进程里就是扩展自己，所以能取到；找不到时 `Image` 返回空
  而不是崩溃，所以测试从源树盯住"这个名字的 imageset 存在且三档齐、尺寸对"——它管的是入库，
  管不了运行时 bundle（那条只有真机能证明，本轮已经截到）。
- 资源进了 `.appex`（`Assets.car`），App 主包不变大；扩展包多了一个 23KB 的 `Assets.car`。
- 裁切参数与像素都在仓里，重跑脚本就能复现；改参数意味着同时改 `faceCropInSource` 与重跑生成，
  测试会拦住"只改了一个"的情况。

## 未证明

- **锁屏卡 16pt** 与**岛展开前区 17pt** 没有出现在这两次截图里：截图当时岛上只有紧凑态。这两处
  的像素与紧凑前槽同一份（17pt 完全一致，16pt 是 51→48 的 0.94 缩放），但没有该尺寸的真机图。
- **浅色锁屏卡上的头像**没有实测：头像自带颜色、不吃 `foregroundStyle`，浅底上深蓝头发与浅米
  皮肤按构造仍然分得开，但没有一张浅底真机截图。
- **控制中心单元**没有变（仍画剪影 `WhaleMark`），也仍然没有在真机上看到它渲染的样子：本轮截到
  的控制中心里没有 Whale 的单元（底部那颗白底蓝球是 Safari）。
- 真机只有 iPhone 17（402pt 宽）。更窄的屏做不出证据（模拟器已删）。
