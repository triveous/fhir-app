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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.pytorch.Module

class PyTorchModuleCacheTest {

  @get:Rule val tempDir = TemporaryFolder()

  @Test
  fun `withModule loads module, returns block result, and destroys module immediately afterward`() {
    val loaded = mockk<Module>(relaxed = true)
    val loadCount = AtomicInteger(0)
    val destroyCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name -> ByteArrayInputStream("weights-$name".toByteArray()) },
        loadModule = {
          loadCount.incrementAndGet()
          loaded
        },
        destroyModule = { module ->
          assertSame(loaded, module)
          destroyCount.incrementAndGet()
        },
      )

    val result =
      cache.withModule(PyTorchModuleCache.MODEL6_ASSET) { module ->
        assertSame(loaded, module)
        assertEquals(0, destroyCount.get())
        "inference-result"
      }

    assertEquals("inference-result", result)
    assertEquals(1, loadCount.get())
    assertEquals(1, destroyCount.get())
  }

  @Test
  fun `withModule destroys module even when inference block throws`() {
    val loaded = mockk<Module>(relaxed = true)
    val destroyCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name -> ByteArrayInputStream("weights-$name".toByteArray()) },
        loadModule = { loaded },
        destroyModule = { destroyCount.incrementAndGet() },
      )

    try {
      cache.withModule<Unit>(PyTorchModuleCache.MODEL8_ASSET) {
        throw IllegalStateException("forward failed")
      }
      fail("Expected IllegalStateException")
    } catch (expected: IllegalStateException) {
      assertEquals("forward failed", expected.message)
    }

    assertEquals(1, destroyCount.get())
  }

  @Test
  fun `sequential withModule calls never keep more than one live module at a time`() {
    val liveModules = AtomicInteger(0)
    val peakLiveModules = AtomicInteger(0)
    val loadCount = AtomicInteger(0)
    val destroyCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name -> ByteArrayInputStream("weights-$name".toByteArray()) },
        loadModule = {
          loadCount.incrementAndGet()
          val current = liveModules.incrementAndGet()
          peakLiveModules.accumulateAndGet(current, Math::max)
          mockk(relaxed = true)
        },
        destroyModule = {
          destroyCount.incrementAndGet()
          liveModules.decrementAndGet()
        },
      )

    listOf(
        PyTorchModuleCache.MODEL6_ASSET,
        PyTorchModuleCache.MODEL8_ASSET,
        PyTorchModuleCache.MODEL82_ASSET,
      )
      .forEach { asset ->
        cache.withModule(asset) {
          assertEquals(1, liveModules.get())
        }
      }

    assertEquals(3, loadCount.get())
    assertEquals(3, destroyCount.get())
    assertEquals(1, peakLiveModules.get())
    assertEquals(0, liveModules.get())
  }

  @Test
  fun `concurrent withModule calls are serialized so peak live modules is 1`() {
    val liveModules = AtomicInteger(0)
    val peakLiveModules = AtomicInteger(0)
    val loadCount = AtomicInteger(0)
    val destroyCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name -> ByteArrayInputStream("weights-$name".toByteArray()) },
        loadModule = {
          loadCount.incrementAndGet()
          val current = liveModules.incrementAndGet()
          peakLiveModules.accumulateAndGet(current, Math::max)
          mockk(relaxed = true)
        },
        destroyModule = {
          destroyCount.incrementAndGet()
          liveModules.decrementAndGet()
        },
      )

    val executor = Executors.newFixedThreadPool(3)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(3)
    try {
      listOf(
          PyTorchModuleCache.MODEL6_ASSET,
          PyTorchModuleCache.MODEL8_ASSET,
          PyTorchModuleCache.MODEL82_ASSET,
        )
        .forEach { asset ->
          executor.submit {
            startGate.await()
            cache.withModule(asset) { Thread.sleep(20) }
            doneGate.countDown()
          }
        }
      startGate.countDown()
      assertTrue(doneGate.await(5, TimeUnit.SECONDS))
    } finally {
      executor.shutdownNow()
    }

    assertEquals(3, loadCount.get())
    assertEquals(3, destroyCount.get())
    assertEquals(1, peakLiveModules.get())
    assertEquals(0, liveModules.get())
  }

  @Test
  fun `ensureAllAssetsExtracted extracts all three assets without calling loadModule`() = runTest {
    val opened = mutableListOf<String>()
    val loadCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name ->
          opened += name
          ByteArrayInputStream("weights-$name".toByteArray())
        },
        loadModule = {
          loadCount.incrementAndGet()
          mockk(relaxed = true)
        },
      )

    cache.ensureAllAssetsExtracted()
    cache.ensureAllAssetsExtracted()

    assertEquals(
      listOf(
        PyTorchModuleCache.MODEL6_ASSET,
        PyTorchModuleCache.MODEL8_ASSET,
        PyTorchModuleCache.MODEL82_ASSET,
      ),
      opened,
    )
    assertEquals(0, loadCount.get())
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
  fun `failed extraction throws and cleans up temp file so subsequent retry succeeds`() {
    val attempts = AtomicInteger(0)
    val expected = mockk<Module>(relaxed = true)
    val destroyCount = AtomicInteger(0)

    val cache =
      PyTorchModuleCache(
        filesDir = tempDir.root,
        appVersionStamp = "67",
        openAsset = { name ->
          if (attempts.getAndIncrement() == 0) {
            throw IOException("transient asset read error")
          }
          ByteArrayInputStream("ok-$name".toByteArray())
        },
        loadModule = { expected },
        destroyModule = { destroyCount.incrementAndGet() },
      )

    try {
      cache.withModule(PyTorchModuleCache.MODEL6_ASSET) {
        fail("Should not invoke block when extraction fails")
      }
      fail("Expected IllegalStateException")
    } catch (_: IllegalStateException) {
      // expected
    }
    assertTrue(
      "Temp file must not remain after failure",
      tempDir.root.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
    )

    val retried = cache.withModule(PyTorchModuleCache.MODEL6_ASSET) { it }
    assertSame(expected, retried)
    assertEquals(2, attempts.get())
    assertEquals(1, destroyCount.get())
  }
}
