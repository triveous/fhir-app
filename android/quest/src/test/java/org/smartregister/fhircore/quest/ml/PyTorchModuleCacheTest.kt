/*
 * Copyright 2026 Indian Institute of Science (IISc)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.smartregister.fhircore.quest.ml

import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.pytorch.Module

class PyTorchModuleCacheTest {

  @get:Rule val tempDir = TemporaryFolder()

  @Test
  fun `getOrLoad and loadAll reuse singleton module instances without reloading`() = runTest {
    val openCount = AtomicInteger(0)
    val loadCount = AtomicInteger(0)
    val modulesByName =
      mapOf(
        PyTorchModuleCache.MODEL6_ASSET to mockk<Module>(relaxed = true),
        PyTorchModuleCache.MODEL8_ASSET to mockk<Module>(relaxed = true),
        PyTorchModuleCache.MODEL82_ASSET to mockk<Module>(relaxed = true),
      )

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "63",
        openAsset = { name ->
          openCount.incrementAndGet()
          ByteArrayInputStream("weights-$name".toByteArray())
        },
        loadModule = { path ->
          loadCount.incrementAndGet()
          modulesByName.getValue(File(path).name)
        },
      )

    val first = cache.loadAll()
    val second = cache.loadAll()

    assertSame(first.module6, second.module6)
    assertSame(first.module8, second.module8)
    assertSame(first.module82, second.module82)
    assertEquals(3, openCount.get())
    assertEquals(3, loadCount.get())
  }

  @Test
  fun `ensureAssetExtracted skips copy when appVersionStamp matches and re-extracts on upgrade or empty file`() {
    val openCount = AtomicInteger(0)
    val cacheV63 =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "63",
        openAsset = { name ->
          openCount.incrementAndGet()
          ByteArrayInputStream("payload-v63-$name".toByteArray())
        },
        loadModule = { mockk(relaxed = true) },
      )

    val path1 = cacheV63.ensureAssetExtracted(PyTorchModuleCache.MODEL6_ASSET)
    val path2 = cacheV63.ensureAssetExtracted(PyTorchModuleCache.MODEL6_ASSET)
    assertNotNull(path1)
    assertEquals(path1, path2)
    assertEquals(1, openCount.get())
    assertEquals("payload-v63-model6.pt", File(path1!!).readText())

    // Empty file must be re-extracted even if version file exists
    File(path1).writeBytes(ByteArray(0))
    val path3 = cacheV63.ensureAssetExtracted(PyTorchModuleCache.MODEL6_ASSET)
    assertEquals(path1, path3)
    assertEquals(2, openCount.get())
    assertTrue(File(path1).length() > 0L)

    // Upgraded app version must re-extract updated asset bytes
    val cacheV64 =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "64",
        openAsset = { name ->
          openCount.incrementAndGet()
          ByteArrayInputStream("payload-v64-$name".toByteArray())
        },
        loadModule = { mockk(relaxed = true) },
      )
    val path4 = cacheV64.ensureAssetExtracted(PyTorchModuleCache.MODEL6_ASSET)
    assertEquals(path1, path4)
    assertEquals(3, openCount.get())
    assertEquals("payload-v64-model6.pt", File(path4!!).readText())
  }

  @Test
  fun `failed load is never cached and cleans up temp file so subsequent retry succeeds`() {
    val attempts = AtomicInteger(0)
    val expected = mockk<Module>(relaxed = true)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "63",
        openAsset = { name ->
          if (attempts.getAndIncrement() == 0) {
            throw IOException("transient asset read error")
          }
          ByteArrayInputStream("ok-$name".toByteArray())
        },
        loadModule = { expected },
      )

    assertNull(cache.getOrLoad(PyTorchModuleCache.MODEL6_ASSET))
    assertTrue(
      "Temp file must not remain after failure",
      tempDir.root.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
    )

    val retried = cache.getOrLoad(PyTorchModuleCache.MODEL6_ASSET)
    assertSame(expected, retried)
    assertEquals(2, attempts.get())
  }
}
