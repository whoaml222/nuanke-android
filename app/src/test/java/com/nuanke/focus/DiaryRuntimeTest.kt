package com.nuanke.focus

import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.compose.runtime.MutableState
import com.nuanke.focus.diary.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], application = NuankeApplication::class)
class DiaryRuntimeTest {
    private val app get() = RuntimeEnvironment.getApplication() as NuankeApplication
    private val autosaves = SupervisorJob()
    private val scope = CoroutineScope(autosaves + Dispatchers.IO)
    private val repositoryDb = lazy { database() }
    private fun database(): DiaryDatabase = DiaryDatabase(app, KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())

    @After fun tearDown() = runBlocking {
        // Stop delayed saves before closing the shared helper, including after assertion failures.
        autosaves.cancelAndJoin()
        if (repositoryDb.isInitialized()) repositoryDb.value.close()
    }

    @Test fun `main to diary handoff keeps own activity visible until both stop`() {
        val main = Any()
        val diary = Any()
        val health = com.nuanke.focus.diagnostics.ServiceDiagnostics
        health.activityVisible(main, true)
        health.activityVisible(diary, true)
        health.activityVisible(main, false)
        assertTrue(health.activityVisible)
        health.activityVisible(diary, false)
        assertFalse(health.activityVisible)
    }

    @Test fun `entries and photos are encrypted in sqlite and transaction failure rolls back`() {
        val db = database()
        try {
            val photo = java.util.UUID.randomUUID().toString()
            val entry = DiaryEntry(title = "private-title-not-in-db", body = "private-body-not-in-db", photos = listOf(photo))
            db.transaction { db.putPhoto(photo, byteArrayOf(10, 20)); db.write(entry) }
            assertEquals(entry, db.entries().single())
            assertArrayEquals(byteArrayOf(10, 20), db.photo(photo))
            db.readableDatabase.rawQuery("SELECT payload FROM entries", null).use { c ->
                c.moveToFirst()
                assertFalse(c.getBlob(0).toString(Charsets.UTF_8).contains(entry.title))
                assertFalse(c.getBlob(0).toString(Charsets.UTF_8).contains(entry.body))
            }
            assertThrows(Exception::class.java) {
                db.transaction { db.write(entry.copy(body = "overwrite")); error("forced failure") }
            }
            assertEquals(entry, db.entries().single())
        } finally { db.close() }
    }

    @Test fun `rapid edits persist newest value and trash can restore`() = runBlocking {
        val db = repositoryDb.value
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        val id = repo.create()
        repeat(100) { value -> repo.edit(id) { it.copy(body = "draft-$value") } }
        repo.load() // Flush all accepted writes through the same repository lock.
        assertEquals("draft-99", db.entries().single().body)
        repo.edit(id) { it.copy(deletedAt = System.currentTimeMillis()) }
        repo.load()
        assertNotNull(db.entries().single().deletedAt)
        repo.edit(id) { it.copy(deletedAt = null) }
        repo.load()
        assertNull(db.entries().single().deletedAt)
    }

    @Test fun `expired trash cleans only its own photos and permanent delete requires trash`() = runBlocking {
        val db = repositoryDb.value
        val removedPhoto = java.util.UUID.randomUUID().toString()
        val keepPhoto = java.util.UUID.randomUUID().toString()
        val keep = DiaryEntry.create().copy(body = "keep", photos = listOf(keepPhoto))
        db.putPhoto(removedPhoto, byteArrayOf(1)); db.putPhoto(keepPhoto, byteArrayOf(2))
        db.write(DiaryEntry(photos = listOf(removedPhoto), deletedAt = System.currentTimeMillis() - DiaryEntry.TRASH_RETENTION))
        db.write(keep)
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        assertEquals(listOf(keep), repo.entries.value)
        assertThrows(Exception::class.java) { db.photo(removedPhoto) }
        assertArrayEquals(byteArrayOf(2), db.photo(keepPhoto))
        try { repo.permanentlyDelete(keep.id); fail("active record must be retained") } catch (_: IllegalStateException) { }
        repo.edit(keep.id) { it.copy(deletedAt = System.currentTimeMillis()) }
        repo.permanentlyDelete(keep.id)
        assertTrue(db.entries().isEmpty())
    }

    @Test fun `save failure retains pending text and retry persists latest draft`() = runBlocking {
        val db = repositoryDb.value
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        val id = repo.create()
        repo.load()
        db.writableDatabase.execSQL("CREATE TRIGGER reject_write BEFORE INSERT ON entries BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        repo.edit(id) { it.copy(body = "first unsaved draft") }
        try { repo.load(); fail("expected injected failure") } catch (_: android.database.SQLException) { }
        assertFalse(repo.saveNow())
        assertTrue(repo.status.value.startsWith("保存失败"))
        assertEquals("first unsaved draft", repo.entries.value.single().body)
        repo.edit(id) { it.copy(body = "latest unsaved draft") }
        db.writableDatabase.execSQL("DROP TRIGGER reject_write")
        assertTrue(repo.saveNow())
        assertEquals("已保存到本机", repo.status.value)
        assertEquals("latest unsaved draft", db.entries().single().body)
    }

    @Test fun `daily password is protected and produces a portable archive`() = runBlocking {
        val repo = DiaryRepository(app, repositoryDb.value, scope)
        repo.load()
        val id = repo.create()
        repo.edit(id) { it.copy(body = "a saved entry") }
        val password = "test-独立备份-123".toCharArray()
        val token = repo.sealPassword(password)
        assertNotEquals(token, repo.sealPassword(password))
        assertArrayEquals(password, repo.openPassword(token))
        val file = java.io.File(app.cacheDir, "daily.nkdiary")
        repo.export(android.net.Uri.fromFile(file), repo.openPassword(token))
        assertEquals(id, DiaryCrypto.restore(file.readBytes(), password).first.entries.single().id)
        assertFalse(DailyBackup.enabled(app))
        DailyBackup.runDue(app)
        assertFalse(DailyBackup.enabled(app))
    }

    @Test fun `retention protects recent future malformed and replaced files`() {
        val now = java.time.LocalDate.of(2026, 1, 5)
        assertTrue(DailyBackup.expired(now.minusDays(30).toString(), now))
        assertFalse(DailyBackup.expired(now.minusDays(29).toString(), now))
        assertFalse(DailyBackup.expired(now.plusDays(2).toString(), now))
        assertFalse(DailyBackup.expired("invalid", now))
        val data = ByteArray(76000) { it.toByte() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data)
        assertTrue(DailyBackup.matchesBackup(data.inputStream(), digest))
        data[0] = 1
        assertFalse(DailyBackup.matchesBackup(data.inputStream(), digest))
    }

    @Test fun `backup merge never overwrites local diary and wrong password changes nothing`() = runBlocking {
        val db = repositoryDb.value
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        val id = repo.create()
        repo.edit(id) { it.copy(body = "local newer content") }
        repo.load()
        val original = repo.entries.value.single()
        val added = DiaryEntry(body = "new from backup")
        val archive = DiaryArchive(entries = listOf(original.copy(body = "old content"), added))
        val bytes = DiaryCrypto.backup(archive, "backup-password".toCharArray()) { error("no photo") }
        val file = java.io.File(app.cacheDir, "merge-test.nkdiary").apply { writeBytes(bytes) }
        val uri = android.net.Uri.fromFile(file)
        try { repo.restore(uri, "wrong-password".toCharArray()); fail("must authenticate archive") } catch (_: Exception) { }
        assertEquals(listOf(original), db.entries())
        assertEquals(1, repo.restore(uri, "backup-password".toCharArray()))
        assertEquals("local newer content", db.entries().first { it.id == id }.body)
        assertEquals(0, repo.restore(uri, "backup-password".toCharArray()))
        assertEquals(2, db.entries().size)
        val output = java.io.File(app.cacheDir, "export-test.nkdiary")
        val password = "export-password".toCharArray()
        repo.export(android.net.Uri.fromFile(output), password)
        assertTrue(password.all { it == '\u0000' })
        assertEquals(2, DiaryCrypto.restore(output.readBytes(), "export-password".toCharArray()).first.entries.size)
    }

    @Test fun `wrong vault key fails closed without resetting existing entries`() {
        val db = database()
        db.write(DiaryEntry(body = "must not erase"))
        db.close()
        val wrong = database()
        try {
            assertThrows(Exception::class.java) { wrong.entries() }
            wrong.readableDatabase.rawQuery("SELECT count(*) FROM entries", null).use { c ->
                c.moveToFirst(); assertEquals(1, c.getInt(0))
            }
        } finally { wrong.close() }
    }

    @Test fun `legacy time migrates durably once without changing date text or audit timestamps`() = runBlocking {
        val db = repositoryDb.value
        val old = DiaryEntry(date = "2026-09-01", body = "keep original", createdAt = 1_790_735_000_000, updatedAt = 1_790_745_000_000)
        db.write(old) // A null time marks an older diary, regardless of JSON field presence.
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        val migrated = db.entries().single()
        assertEquals(old.withRecordedTime(), migrated)
        assertNotNull(migrated.time)
        val reopened = DiaryRepository(app, db, scope)
        reopened.load()
        assertEquals(migrated, reopened.entries.value.single())
    }

    @Test fun `failed migration does not expose partially migrated entries and can retry`() = runBlocking {
        val db = repositoryDb.value
        val old = DiaryEntry(date = "2026-09-01", body = "untouched")
        db.write(old)
        db.writableDatabase.execSQL("CREATE TRIGGER reject_migration BEFORE INSERT ON entries BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        val repo = DiaryRepository(app, db, scope)
        try { repo.load(); fail("expected migration failure") } catch (_: android.database.SQLException) { }
        assertTrue(repo.entries.value.isEmpty())
        assertEquals(old, db.entries().single())
        db.writableDatabase.execSQL("DROP TRIGGER reject_migration")
        repo.load()
        assertEquals(old.withRecordedTime(), repo.entries.value.single())
    }

    @Test fun `database always serializes date time and creation even when equal to defaults`() {
        val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = DiaryDatabase(app, secret)
        try {
            val entry = DiaryEntry.create()
            db.write(entry)
            db.readableDatabase.rawQuery("SELECT payload FROM entries WHERE id=?", arrayOf(entry.id)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                val plain = DiaryCrypto.decrypt(cursor.getBlob(0), secret, "entry:${entry.id}").toString(Charsets.UTF_8)
                val fields = kotlinx.serialization.json.Json.parseToJsonElement(plain) as kotlinx.serialization.json.JsonObject
                assertEquals(kotlinx.serialization.json.JsonPrimitive(entry.date), fields["date"])
                assertEquals(kotlinx.serialization.json.JsonPrimitive(entry.time), fields["time"])
                assertEquals(kotlinx.serialization.json.JsonPrimitive(entry.createdAt), fields["createdAt"])
            }
        } finally { db.close() }
    }

    @Test fun `manual recorded time persists across edits trash reload and backup restore`() = runBlocking {
        val db = repositoryDb.value
        val repo = DiaryRepository(app, db, scope)
        repo.load()
        val id = repo.create()
        val createdAt = repo.entries.value.single().createdAt
        assertNotNull(repo.entries.value.single().time)
        repo.edit(id) { it.copy(date = "2026-08-15", time = "10:23") }
        repeat(10) { value -> repo.edit(id) { it.copy(body = "later edit $value") } }
        repo.edit(id) { it.copy(deletedAt = System.currentTimeMillis()) }
        repo.load()
        repo.edit(id) { it.copy(deletedAt = null) }
        repo.load()
        val saved = db.entries().single()
        assertEquals("10:23", saved.time)
        assertEquals("2026-08-15", saved.date)
        assertEquals(createdAt, saved.createdAt)
        val backed = saved.copy(id = java.util.UUID.randomUUID().toString(), time = "22:23")
        val bytes = DiaryCrypto.backup(DiaryArchive(entries = listOf(backed)), "backup-password".toCharArray()) { error("no photo") }
        val file = java.io.File(app.cacheDir, "recorded-time.nkdiary").apply { writeBytes(bytes) }
        assertEquals(1, repo.restore(android.net.Uri.fromFile(file), "backup-password".toCharArray()))
        assertEquals(backed, db.entries().first { it.id == backed.id })
        val reopened = DiaryRepository(app, db, scope)
        reopened.load()
        assertEquals("10:23", reopened.entries.value.first { it.id == id }.time)
    }

    @Test fun `diary starts locked blocks screenshots and saves no content or unlock flag`() {
        val controller = Robolectric.buildActivity(DiaryActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(activity.unlocked)
        assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        val state = Bundle()
        controller.saveInstanceState(state)
        assertNull(state.get("unlocked"))
        assertNull(state.get("body"))
        controller.pause().stop().destroy()
    }

    @Test fun `native time picker is secure uses 24 hours and saves only on confirmation`() {
        val controller = Robolectric.buildActivity(DiaryActivity::class.java).setup()
        val activity = controller.get()
        var chosen: String? = null
        val picker = diaryTimePicker(activity, "10:23") { chosen = it }
        picker.show()
        val viewId = activity.resources.getIdentifier("timePicker", "id", "android")
        val widget = requireNotNull(picker.findViewById<android.widget.TimePicker>(viewId))
        assertTrue(widget.is24HourView)
        assertEquals(10, widget.hour)
        assertEquals(23, widget.minute)
        assertTrue(picker.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        picker.updateTime(22, 23)
        picker.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        assertNull(chosen)
        val confirmed = diaryTimePicker(activity, "22:23") { chosen = it }
        confirmed.show()
        confirmed.updateTime(0, 5)
        confirmed.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        assertEquals("00:05", chosen)
        picker.dismiss(); confirmed.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun `leaving diary relocks and missing device credential never unlocks`() {
        val controller = Robolectric.buildActivity(DiaryActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(false)
        activity.authenticate()
        assertFalse(activity.unlocked)
        assertFalse(activity.authBusy)
        assertTrue(activity.authMessage.contains("锁屏密码"))
        val state = ReflectionHelpers.getField<MutableState<Boolean>>(activity, "unlocked\$delegate")
        state.value = true
        assertTrue(activity.unlocked)
        controller.pause().stop()
        assertFalse(activity.unlocked)
        controller.destroy()
    }
}
