package com.io.iot.robot.base.data.local

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.io.iot.robot.base.data.remote.encodeAction
import com.io.iot.robot.base.domain.action.ActionDefinition
import com.io.iot.robot.base.domain.action.ActionDraft
import com.io.iot.robot.base.domain.patrol.MissReason
import com.io.iot.robot.base.domain.patrol.MissingPhoto
import com.io.iot.robot.base.domain.patrol.PatrolRun
import com.io.iot.robot.base.domain.patrol.PatrolVisit
import com.io.iot.robot.base.domain.patrol.PhotoLimit
import com.io.iot.robot.base.domain.patrol.RunDetails
import com.io.iot.robot.base.domain.patrol.RunResult
import com.io.iot.robot.base.domain.robot.RobotError
import com.io.iot.robot.base.domain.robot.robotError
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryStoreTest {
    private val folder = createTempDirectory().toFile()
    private val photos = File(folder, "photos")
    private var count = 0
    private val database by lazy(::openDatabase)

    private fun openDatabase() =
        Room
            .databaseBuilder<AppDatabase>(File(folder, "test.db").path)
            .setDriver(BundledSQLiteDriver())
            .build()

    private fun store(limitBytes: Long = PhotoLimit.TOTAL_BYTES) =
        RoomHistoryStore(database, FolderPhotoFiles(photos), { "name-${++count}" }, { 9000 }, limitBytes)

    @AfterTest
    fun clean() {
        database.close()
        folder.deleteRecursively()
    }

    private fun details(
        number: Int,
        result: RunResult? = RunResult.COMPLETED,
    ) = RunDetails(
        PatrolRun("r$number", number * 1000L, result?.let { number * 1000L + 500 }, 500, result, true, false),
        listOf(
            PatrolVisit("v$number", 0, "玄関", 1, true, null, 24.5, null, true, "p$number", number * 1000L),
            PatrolVisit("w$number", 1, "居間", 2, false, MissReason.LOST, null, 40.0, false, null, number * 1000L),
        ),
    )

    private fun photo(number: Int) = MissingPhoto("p$number", number * 1000L)

    /** 新しい順に渡して、写真も置く。 */
    private suspend fun RoomHistoryStore.fill(
        robotId: String,
        vararg numbers: Int,
        bytes: Int = 100,
    ) {
        val start = startSync(robotId).getOrThrow()
        val ids = numbers.map { "r$it" }
        savePage(robotId, start.firstOrder, ids, numbers.map { details(it) }).getOrThrow()
        finishSync(robotId, ids.toSet()).getOrThrow()
        missingPhotos(robotId).getOrThrow().forEach { savePhoto(robotId, it, ByteArray(bytes)).getOrThrow() }
    }

    private suspend fun RoomHistoryStore.shown(robotId: String = "robot-1") =
        history(robotId).first().runs.map { it.details.run.id }

    @Test
    fun keepsTheHistoryAcrossARestart() =
        runTest {
            store().fill("robot-1", 2, 1)
            val reopened = store()
            val history = reopened.history("robot-1").first()
            assertEquals(listOf(details(2), details(1)), history.runs.map { it.details })
            assertEquals(setOf("p2"), history.runs.first().photoIds)
            assertEquals(9000, history.syncedAtMs)
            assertEquals(100, reopened.photo("robot-1", "p1").getOrThrow()?.size)
            assertEquals(200, reopened.photoBytes.first())
            // ほかの機体には見せない
            assertEquals(emptyList(), reopened.shown("robot-2"))
            assertNull(reopened.photo("robot-2", "p1").getOrThrow())
        }

    @Test
    fun keepsTheOrderOfTheRobot() =
        runTest {
            val store = store()
            val first = store.startSync("robot-1").getOrThrow()
            assertEquals(emptySet(), first.finishedRunIds)
            // 時計が戻っていても、一覧の順のまま並べる
            store.savePage("robot-1", first.firstOrder, listOf("r1", "r9"), listOf(details(1), details(9, null)))
            assertEquals(listOf("r1", "r9"), store.shown())
            // 最後まで読めるまでは、取り込んだ時刻を出さない
            assertNull(store.history("robot-1").first().syncedAtMs)
            val second = store.startSync("robot-1").getOrThrow()
            assertEquals(setOf("r1"), second.finishedRunIds)
            store.savePage("robot-1", second.firstOrder, listOf("r5", "r1"), listOf(details(5)))
            store.savePage("robot-1", second.firstOrder - 2, listOf("r9", "r2"), listOf(details(9), details(2)))
            assertEquals(listOf("r5", "r1", "r9", "r2"), store.shown())
        }

    /** P4b-09。 */
    @Test
    fun removesWhatIsNoLongerOnTheRobot() =
        runTest {
            val store = store()
            store.fill("robot-1", 3, 2, 1)
            store.fill("robot-2", 1)
            store.protect(setOf("p2"))
            assertTrue(store.finishSync("robot-1", setOf("r3")).isSuccess)
            assertEquals(listOf("r3"), store.shown())
            // 開いていても、本体で消したものは残さない
            assertNull(store.photo("robot-1", "p2").getOrThrow())
            assertEquals(1, store.photo("robot-2", "p1").getOrThrow()?.let { 1 })
            assertEquals(2, photos.list()?.size)
        }

    /** P4b-08。 */
    @Test
    fun halfWrittenPhotosAreRemoved() =
        runTest {
            val store = store()
            store.fill("robot-1", 1)
            File(photos, "name-77.jpg.tmp").writeBytes(ByteArray(10))
            File(photos, "name-78.jpg").writeBytes(ByteArray(10))
            store.startSync("robot-1").getOrThrow()
            assertEquals(1, photos.list()?.size)
            // ファイルだけが消えていたら、次に読み直す
            photos.listFiles()!!.single().delete()
            assertEquals(emptyList(), store.missingPhotos("robot-1").getOrThrow())
            assertNull(store.photo("robot-1", "p1").getOrThrow())
            assertEquals(listOf(photo(1)), store.missingPhotos("robot-1").getOrThrow())
        }

    /** P4b-10。 */
    @Test
    fun removesTheOldestPhotosOverTheLimit() =
        runTest {
            val store = store(limitBytes = 350)
            store.fill("robot-1", 3, 1)
            store.fill("robot-2", 2)
            assertEquals(300, store.photoBytesSince(1000).getOrThrow())
            assertEquals(200, store.photoBytesSince(2000).getOrThrow())
            store.protect(setOf("p1"))
            val content = ByteArray(100) { 7 }
            store.savePhoto("robot-1", photo(4), content).getOrThrow()
            // 開いている p1 を残し、機体によらず、その次に古いものを消す
            assertNull(store.photo("robot-2", "p2").getOrThrow())
            assertEquals(100, store.photo("robot-1", "p1").getOrThrow()?.size)
            assertContentEquals(content, store.photo("robot-1", "p4").getOrThrow())
            store.protect(emptySet())
            store.savePhoto("robot-1", photo(5), content).getOrThrow()
            assertNull(store.photo("robot-1", "p1").getOrThrow())
            assertEquals(3, photos.list()?.size)
            // 記録は残す
            assertEquals(listOf("r2"), store.shown("robot-2"))
        }

    /** P4b-10。上限の値そのもので確かめる。 */
    @Test
    fun keepsAtMostTwoHundredMegabytes() =
        runTest {
            val store = store()
            val size = 4_000_000
            for (number in 1..52) store.savePhoto("robot-1", photo(number), ByteArray(size)).getOrThrow()
            assertEquals(200_000_000, store.photoBytes.first())
            assertEquals(200_000_000, photos.listFiles()!!.sumOf { it.length() })
            assertNull(store.photo("robot-1", "p2").getOrThrow())
            assertEquals(size, store.photo("robot-1", "p3").getOrThrow()?.size)
        }

    /** P4b-10。 */
    @Test
    fun unpairingRemovesEverythingOfThatRobot() =
        runTest {
            val store = store()
            store.fill("robot-1", 2, 1)
            store.fill("robot-2", 1)
            assertTrue(store.removeAll("robot-1").isSuccess)
            assertEquals(emptyList(), store.shown())
            assertEquals(1, photos.list()?.size)
            assertEquals(listOf("r1"), store.shown("robot-2"))
        }

    @Test
    fun failuresAreReturned() =
        runTest {
            // フォルダーの場所がファイルなので、書けない
            photos.writeText("")
            val store = store()
            assertEquals(RobotError.STORAGE_FAILED, store.savePhoto("robot-1", photo(1), ByteArray(1)).robotError)
            assertEquals(0, store.photoBytes.first())
        }

    @Test
    fun aBrokenDatabaseDoesNotStopTheApp() =
        runTest {
            File(folder, "test.db").writeText("not a database".repeat(100))
            val store = store()
            assertEquals(emptyList(), store.shown())
            assertEquals(0, store.photoBytes.first())
            assertEquals(RobotError.STORAGE_FAILED, store.startSync("robot-1").robotError)
        }

    /** P4b-11。版 2 のアプリで残した下書きを、更新で失わず、履歴も使える。 */
    @Test
    fun draftsSurviveTheUpgrade() =
        runTest {
            val base = ActionDefinition("wave", "手を振る", 1000)
            val file = File("schemas/${AppDatabase::class.qualifiedName}/2.json")
            val old =
                Json
                    .parseToJsonElement(file.readText())
                    .jsonObject
                    .getValue("database")
                    .jsonObject
            BundledSQLiteDriver().open(File(folder, "test.db").path).use { connection ->
                for (table in old.getValue("entities").jsonArray.map { it.jsonObject }) {
                    val name = table.getValue("tableName").jsonPrimitive.content
                    val create = table.getValue("createSql").jsonPrimitive.content
                    connection.execSQL(create.replace("\${TABLE_NAME}", name))
                }
                old.getValue("setupQueries").jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
                connection.execSQL("PRAGMA user_version = 2")
                val text = encodeAction(base)
                connection.execSQL("INSERT INTO action_drafts VALUES ('robot-1', 'wave', '$text', '$text', 7, 5)")
            }
            val drafts = RoomActionDraftStore(database) { 1 }.drafts("robot-1").first()
            assertEquals(listOf(ActionDraft(base, base, baseRevision = 7)), drafts)
            store().fill("robot-1", 1)
            assertEquals(listOf("r1"), store().shown())
        }
}
