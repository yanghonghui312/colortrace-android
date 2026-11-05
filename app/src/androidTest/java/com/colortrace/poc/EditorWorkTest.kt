package com.colortrace.poc

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.ContentModel
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3Recipe
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class EditorWorkTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun finishingPreviewCannotEndAnotherOperation() {
        val ops = UiOperations()
        val source = ops.begin(UiOperations.Kind.Source, "source")
        val render = ops.begin(UiOperations.Kind.Render, "render")
        assertTrue(ops.changingSource)
        ops.finish(render)
        ops.progress(render, "late progress")
        assertTrue(ops.busy)
        assertEquals("source", ops.text)
        val save = ops.begin(UiOperations.Kind.Save, "save")
        ops.finish(source)
        assertFalse(ops.changingSource)
        assertTrue(ops.busy)
        assertEquals("save", ops.text)
        ops.finish(save)
        assertFalse(ops.busy)
    }

    @Test fun savedRequestFreezesMutableInputAndKeepsItsSource() {
        val dev = DevelopSpec.DEFAULTS.toMutableMap().apply { put("exposure", 1f) }
        val film = FilmLayer.DEFAULTS.toMutableMap()
        val session = Session(ContentModel.None(), null, identityOnly = true)
        val request = SaveRequest.capture(session, Uri.parse("file:///generated.png"), ExportSize.ORIGINAL,
            EditorAdjustments(0.7f, ProtectMode.CHROMA, 0.8f, true, dev, film, null, null))
        dev["exposure"] = -2f
        film["grain_on"] = 1f
        assertSame(session, request.session)
        assertEquals(1f, request.adjustments.develop!!["exposure"]!!, 0f)
        assertEquals(0f, request.adjustments.filmValues["grain_on"]!!, 0f)
        assertEquals(0.7f, request.adjustments.strength, 0f)
    }

    @Test fun uiImportApiKeepsDevelopAndCurveEvenWhenOverwriting() = runBlocking {
        val name = "T-ui-import-${System.nanoTime()}"
        val repo = EngineRepository(ctx)
        val methods = mapOf("lab_stats" to JSONObject(TestIO.assetText("goldens/lab_stats_preset.json")))
        val dev = JSONObject().put("developEnabled", true)
            .put("devValues", JSONObject().put("exposure", 0.6))
            .put("devCurvePts", JSONArray().put(JSONArray(listOf(0, 0))).put(JSONArray(listOf(255, 230))))
        val entry = PresetStore.save(ctx, name, methods, null, dev)
        try {
            val parsed = repo.parseImportableBundle(PresetStore.load(ctx, entry.id)!!.toString(), name)
            val imported = PresetStore.saveImported(ctx, parsed)
            assertEquals(entry.id, imported.id)
            assertEquals(dev.toString(), PresetStore.devSection(ctx, imported.id)!!.toString())
            val prepared = EditorSourceLoader.library(repo, ctx, imported)
            assertTrue(prepared.develop!!.enabled)
            assertEquals(0.6f, prepared.develop!!.values["exposure"]!!, 0f)
            assertEquals(2, prepared.develop!!.curve!!.size)
        } finally { PresetStore.delete(ctx, entry.id) }
    }

    @Test fun identitySessionSurvivesSnapshotAndKeepsRenderingMath() = runBlocking {
        val file = File(ctx.filesDir, "session_snapshot.json")
        val backup = file.takeIf { it.exists() }?.readBytes()
        try {
            val snapshot = SessionSnapshotStore.Snapshot(null, null, null, null, "identity", emptyList(), -1,
                0.7f, "OFF", 1f, true, DevelopSpec.DEFAULTS + ("exposure" to 0.4f), identity = true)
            SessionSnapshotStore.save(ctx, snapshot)
            val read = SessionSnapshotStore.load(ctx)!!
            assertTrue(read.usable)
            assertTrue(read.identity)
            assertFalse(SessionSnapshotStore.saveIfCurrent(ctx, snapshot.copy(strength = 0.1f)) { false })
            assertEquals(0.7f, SessionSnapshotStore.load(ctx)!!.strength, 0f)
            val repo = EngineRepository(ctx)
            val restored = SessionRestore.rebuild(repo, ctx, read, engine = EngineBox.engineDispatcher)
            assertTrue(restored.session.identityOnly)
            assertEquals("identity", restored.session.methodKind)
            val a = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff6688aa.toInt()) }
            val b = a.copy(Bitmap.Config.ARGB_8888, false)
            val fromIdentity = TiledPipeline(restored.session.model, null).processToJpeg(a,
                ProtectMode.OFF, 0.7f, snapshot.devValues)
            val fromPreviousIdentity = TiledPipeline(ContentModel.None(), null).processToJpeg(b,
                ProtectMode.OFF, 0.7f, snapshot.devValues)
            assertArrayEquals("Source identity changes metadata, not pixels", fromPreviousIdentity.bytes, fromIdentity.bytes)
        } finally {
            SessionSnapshotStore.clear(ctx)
            backup?.let { file.writeBytes(it) }
        }
    }

    @Test fun activeAndReplacedBatchJobsCannotBeDiscarded() {
        val file = File(ctx.filesDir, "batch_resume.json")
        val backup = file.takeIf { it.exists() }?.readBytes()
        val bus = BatchBus.state.value
        assertFalse(bus?.running == true)
        try {
            val old = BatchResumeStore.BatchJob(null, null, "OFF", 1f, 1f, false, emptyMap(),
                listOf("file:///generated.png"), emptySet(), identity = true)
            BatchResumeStore.save(ctx, old)
            assertTrue(BatchBus.reserve(old))
            assertFalse(BatchBus.reserve(old.copy()))
            assertFalse(BatchResumeStore.discardInactive(ctx, old.jobId))
            BatchBus.state.value = null
            val next = old.copy(jobId = "next-${System.nanoTime()}")
            BatchResumeStore.save(ctx, next)
            assertFalse(BatchResumeStore.discardInactive(ctx, old.jobId))
            assertEquals(next, BatchResumeStore.load(ctx))
            assertTrue(BatchResumeStore.load(ctx)!!.identity)
            assertTrue(BatchResumeStore.discardInactive(ctx, next.jobId))
            assertNull(BatchResumeStore.load(ctx))
        } finally {
            BatchBus.state.value = bus
            BatchResumeStore.clear(ctx)
            backup?.let { file.writeBytes(it) }
        }
    }

    @Test fun readingHistoryTargetDoesNotAdvanceCursor() {
        val initial = EditState(1f, ProtectMode.OFF, 1f, false, DevelopSpec.DEFAULTS, FilmLayer.DEFAULTS,
            Np3Recipe("base"), source = EditSource(np3Json = Np3Codec.toJson(Np3Recipe("base")).toString()))
        val history = EditHistory(initial)
        history.push(initial.copy(strength = 0.5f))
        assertEquals(0, history.stateAt(0)!!.source.variants.size)
        assertEquals(1, history.cursorPos())
        assertNull(history.moveTo(-1))
        assertEquals(1, history.cursorPos())
        assertEquals(initial, history.moveTo(0))
        assertEquals(0, history.cursorPos())
    }
}
