/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.utils

import org.fcitx.fcitx5.android.BuildConfig

object Const {
    const val versionName = "${BuildConfig.VERSION_NAME}-${BuildConfig.BUILD_TYPE}"
    // 中州鹅·自用版：本构建来自这个 fork，更新检查与关于页都指向它。
    const val githubRepo = "https://github.com/zghnby0825/Zhongzhoueeee"
    // 手册仍在上游的 docs 分支（fork 不维护文档分支），所以文档链接单独指向上游。
    const val upstreamRepo = "https://github.com/SandyYuR/Zhongzhou-Goose"
    const val licenseSpdxId = "LGPL-2.1-or-later"
    const val licenseUrl = "https://www.gnu.org/licenses/old-licenses/lgpl-2.1"
    // Pin the code link to this APK; manuals are maintained on the docs branch.
    val sourceRevision = BuildConfig.BUILD_GIT_HASH.substringBefore('-')
    val sourceUrl = "$githubRepo/tree/$sourceRevision"
    const val directRimeGuideUrl = "$upstreamRepo/blob/docs/docs/manual/DIRECT_RIME_USER_GUIDE_zh-CN.md"
    const val directRimeMaintainerUrl = "$upstreamRepo/blob/docs/docs/maintainer/DIRECT_RIME_MAINTAINER_GUIDE_zh-CN.md"
    const val releasesUrl = "$githubRepo/releases"
    val privacyPolicyUrl = "$directRimeGuideUrl#隐私与数据"
    val faqUrl = "$directRimeGuideUrl#常见问题"
}
