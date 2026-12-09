# 笔画筛选数据来源与许可

本目录保存可离线重现的原始资料；Android 运行时只读生成的 `native/rime-data/stroke-filter.tsv`，不下载资料。

## 来源

1. `sources/stroke.dict.yaml`：rime/rime-stroke，提交 `1e8fff9b9494ddec23b0cbc526bcfd8171a6fd48`。
   - https://github.com/rime/rime-stroke/tree/1e8fff9b9494ddec23b0cbc526bcfd8171a6fd48
   - LGPL-3.0-only；保留原表头署名、来源说明和 `sources/LICENSE.rime-stroke`（LGPLv3；结合GPLv3使用）。完整GPLv3见 `sources/COPYING.GPL-3.0`。
   - 原表包括CNS11643资料、北大中文论坛资料和后续扩充，具体署名以原文件表头为准。
2. `sources/stroke-order.tsv`：Sraw/youmo-ime，提交 `8f78e8f3ef84f343c40c4d9bde8449a5a75123d8`。
   - https://github.com/Sraw/youmo-ime/blob/8f78e8f3ef84f343c40c4d9bde8449a5a75123d8/lexicon/stroke-order.tsv
   - 最初来自 cnchar（MIT），之后经Youmo作者维护校正；保留原文件全部说明及MIT许可。项目代码LGPL-2.1-or-later，不将资料误称为官方授权数据库。
   - cnchar原始提交 `b8397db3e08e88ebbf8acf92b5cbab1a7e4c1550`。更早来源原文件注明没有说明。

## 轨迹识别代码

`app/src/main/java/org/fcitx/fcitx5/android/input/keyboard/StrokeShape.kt` 根据同一 Youmo 提交的 `lib/ime-core/src/main/kotlin/org/fcitx/fcitx5/android/input/keyboard/StrokeShape.kt` 适配；LGPL-2.1-or-later，保留源码署名、来源和专利提示。主要改动为中州鹅触摸状态/动作接线；不是完整汉字手写模型。代码许可见项目根目录LICENSE，随安装包放入COPYING.project。

## 转换政策

大陆笔顺表包含的字仅采用该表笔顺；缺字回退rime-stroke全部笔顺变体。保留补充平面Unicode字符，不沿用Youmo回退表仅BMP的限制。映射横/提=h，竖/竖钩=s，撇=p，点/捺=n，折=z。不改写、排序或增加Rime候选；仅匹配候选首字的笔顺前缀。

生成：`python3 tools/stroke-data/generate.py`；核验：`python3 tools/stroke-data/generate.py --check`。
脚本固定原始文件SHA-256；统计和输出SHA-256在manifest.json。

发布时须随分发保留来源和许可、提供对应源资料与生成脚本。本说明不表示已完成专利法律核查。Youmo轨迹识别代码提及CN101620480B；开源许可不等于专利许可。
