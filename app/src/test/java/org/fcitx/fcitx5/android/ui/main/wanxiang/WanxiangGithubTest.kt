/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.wanxiang

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class WanxiangGithubTest {
    @Test fun credentialsAreRestrictedToHttpsApiRequestsForTheWanxiangRepositories() {
        val token = "test_token"
        fun request(url: String) = WanxiangGithub.apiRequest(Request.Builder().url(url).header("Authorization", "Bearer $token").build(), token)
        assertEquals("Bearer $token", request("https://api.github.com/repos/amzxyz/rime-wanxiang/releases/latest").header("Authorization"))
        assertEquals("Bearer $token", request("https://api.github.com/repos/amzxyz/rime-wanxiang-data/releases/tags/LTS").header("Authorization"))
        for (url in listOf("https://github.com/amzxyz/rime-wanxiang/releases/latest/download/a.zip", "https://raw.githubusercontent.com/amzxyz/rime-wanxiang-data/wanxiang/extra-dicts.json",
            "https://objects.githubusercontent.com/file", "https://api.github.com/repos/other/repository/releases", "http://api.github.com/repos/amzxyz/rime-wanxiang/releases/latest",
            "https://api.github.com/repos/amzxyz/RIME-LMDG/releases/tags/LTS", "https://api.github.com/user"
        )) assertNull(url, request(url).header("Authorization"))
    }

    @Test fun githubModelsUseTheCurrentLtsRepositoryForMetadataAndFallback() {
        val model = WanxiangSelection(source = WanxiangSelection.Source.GITHUB, scope = WanxiangSelection.Scope.MODEL)
            .packages().single()
        val download = "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/${model.name}"
        assertEquals(download, model.url)
        var metadataRequest: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            metadataRequest = request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(404).message("Not Found").body("".toResponseBody()).build()
        }.build()
        assertEquals(download, WanxiangGithub.downloadUrl(client, model))
        assertEquals("https://api.github.com/repos/amzxyz/rime-wanxiang-data/releases/tags/LTS", metadataRequest?.url.toString())
    }

    @Test fun tokensAreNormalizedWithoutAcceptingHeaderInjection() {
        assertEquals("ghp_example", WanxiangGithub.normalize(" Bearer ghp_example "))
        assertEquals("", WanxiangGithub.normalize("  "))
        assertTrue(runCatching { WanxiangGithub.normalize("ghp_example\nX-Header: value") }.isFailure)
    }
}
