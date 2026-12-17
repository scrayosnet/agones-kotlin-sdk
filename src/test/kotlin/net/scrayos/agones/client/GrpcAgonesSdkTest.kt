package net.scrayos.agones.client

import agones.dev.sdk.Sdk.GameServer
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.extensions.system.withEnvironment
import io.kotest.matchers.maps.shouldHaveKey
import io.kotest.matchers.nulls.shouldBeNull
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import net.scrayos.agones.client.AgonesSdk.Alpha
import net.scrayos.agones.client.AgonesSdk.Beta
import net.scrayos.agones.client.AgonesSdk.Companion.METADATA_KEY_PREFIX
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.output.WaitingConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Testcontainers
internal class GrpcAgonesSdkTest {

    @Container
    private val sdkContainer: GenericContainer<*> = GenericContainer(
        DockerImageName.parse("us-docker.pkg.dev/agones-images/release/agones-sdk:1.63.0"),
    )
        .withCommand(
            "--local",
            "--address=0.0.0.0",
            "--sdk-name=AgonesClientSDK",
            "--grpc-port=$GRPC_PORT",
            "--http-port=$HTTP_PORT",
            "--feature-gates=SidecarContainers=true",
        )
        .withExposedPorts(GRPC_PORT, HTTP_PORT)
        .waitingFor(
            Wait
                .forHttp("/")
                .forPort(HTTP_PORT)
                .forStatusCode(404),
        )
    private lateinit var sdk: GrpcAgonesSdk
    private lateinit var logConsumer: WaitingConsumer

    @BeforeEach
    fun beforeEach() {
        sdk = GrpcAgonesSdk(
            sdkContainer.host,
            sdkContainer.getMappedPort(GRPC_PORT),
        )
        logConsumer = WaitingConsumer()
        sdkContainer.followOutput(logConsumer)
    }

    @AfterEach
    fun afterEach() {
        sdk.close()
    }

    @Test
    @DisplayName("Should have default values for construction")
    fun shouldHaveDefaultConstructionValues() {
        // when
        val testSdk = GrpcAgonesSdk()

        // then
        assertEquals("127.0.0.1", testSdk.host)
        assertEquals(9357, testSdk.port)

        // cleanup
        testSdk.close()
    }

    @Test
    @DisplayName("Should be ready after #ready()")
    fun shouldBeReady() = runTest {
        // when
        sdk.ready()

        // then
        assertTrue(containsLogLine("Ready request has been received!", WAIT_TIMEOUT_MILLIS))
        assertEquals("Ready", sdk.gameServer().status.state)
    }

    @Test
    @DisplayName("Should send health ping")
    fun shouldSendHealthPing() = runTest {
        // when
        sdk.health()

        // then
        assertTrue(containsLogLine("Health stream closed.", WAIT_TIMEOUT_MILLIS))
        assertTrue(containsLogLine("Health Ping Received!", count = 1))
    }

    @Test
    @DisplayName("Should send no health ping")
    fun shouldSendNoHealthPing() = runTest {
        // when
        sdk.health(flowOf())

        // then
        assertTrue(containsLogLine("Health stream closed.", WAIT_TIMEOUT_MILLIS))
        assertTrue(containsLogLine("Health Ping Received!", count = 0))
    }

    @ParameterizedTest(name = "#health({0})")
    @ValueSource(ints = [1, 2, 3, 4, 5, 10, 11, 100])
    @DisplayName("Should send consecutive health pings")
    fun shouldSendHealthPings(pings: Int) = runTest {
        // given
        val flowValues = mutableListOf<Unit>()
        for (i in 0 until pings) {
            flowValues.add(Unit)
        }

        // when
        sdk.health(flowOf(*flowValues.toTypedArray()))

        // then
        assertTrue(containsLogLine("Health stream closed.", WAIT_TIMEOUT_MILLIS))
        assertTrue(containsLogLine("Health Ping Received!", count = pings))
    }

    @ParameterizedTest(name = "#reserve({0})")
    @ValueSource(ints = [0, 10, 13423, 1000000])
    @DisplayName("Should be reserved after reserve(int)")
    fun shouldBeReserved(seconds: Int) = runTest {
        // when
        sdk.reserve(seconds.toLong())

        // then
        val logLine: String = getLogLines("Reserve request has been received!", WAIT_TIMEOUT_MILLIS).first()
        val logObj = Json.parseToJsonElement(logLine).jsonObject
        logObj shouldHaveKey "duration"
        val duration = logObj["duration"]!!.jsonObject
        assertEquals("Reserved", sdk.gameServer().status.state)
        if (seconds == 0) {
            duration["seconds"].shouldBeNull()
        } else {
            assertEquals(seconds.toLong(), duration["seconds"]!!.jsonPrimitive.long)
        }
    }

    @ParameterizedTest(name = "#reserve({0})")
    @ValueSource(ints = [-1, -10, -12312, -1000000])
    @DisplayName("Should throw IAE on negative reserve seconds")
    fun shouldThrowOnNegativeReserveSeconds(seconds: Int) = runTest {
        // when, then
        assertFailsWith<IllegalArgumentException> {
            sdk.reserve(seconds.toLong())
        }
    }

    @Test
    @DisplayName("Should be allocated after #allocate()")
    fun shouldBeAllocated() = runTest {
        // when
        sdk.allocate()

        // then
        assertTrue(containsLogLine("Allocate request has been received!", WAIT_TIMEOUT_MILLIS))
        assertEquals("Allocated", sdk.gameServer().status.state)
    }

    @Test
    @DisplayName("Should be shut down after #shutdown()")
    fun shouldBeShutDown() = runTest {
        // when
        sdk.shutdown()

        // then
        assertTrue(containsLogLine("Shutdown request has been received!", WAIT_TIMEOUT_MILLIS))
        assertEquals("Shutdown", sdk.gameServer().status.state)
    }

    @ParameterizedTest(name = "#label(\"{0}\", \"{1}\")")
    @CsvSource("valid_key,example", "example-key,anotherexample", "very1ongk3y,___")
    @DisplayName("Should set label")
    fun shouldSetLabel(key: String, value: String?) = runTest {
        // when
        sdk.label(key, value!!)

        // then
        val logLine: String = getLogLines("Setting label", WAIT_TIMEOUT_MILLIS).first()
        val valuesObject = Json.parseToJsonElement(logLine).jsonObject["values"]!!.jsonObject
        val gameServer: GameServer = sdk.gameServer()
        assertEquals(key, valuesObject["key"]!!.jsonPrimitive.content)
        assertTrue(gameServer.objectMeta.labelsMap.containsKey(METADATA_KEY_PREFIX + key))
        assertEquals(value, valuesObject["value"]!!.jsonPrimitive.content)
        assertTrue(gameServer.objectMeta.labelsMap.containsValue(value))
    }

    @ParameterizedTest(name = "#label(\"{0}\", \"example\")")
    @ValueSource(strings = ["", "_", "ae-", "-ae"])
    @DisplayName("Should throw IAE on invalid label key")
    fun shouldThrowOnInvalidLabelKey(key: String?) = runTest {
        // when, then
        assertFailsWith<IllegalArgumentException> {
            sdk.label(key!!, "example")
        }
    }

    @ParameterizedTest(name = "#annotation(\"{0}\", \"{1}\")")
    @CsvSource("valid_key,example", "example-key,anotherexample", "very1ongk3y,___")
    @DisplayName("Should set annotation")
    fun shouldSetAnnotation(key: String, value: String?) = runTest {
        // when
        sdk.annotation(key, value!!)

        // then
        val logLine: String = getLogLines("Setting annotation", WAIT_TIMEOUT_MILLIS).first()
        val valuesObject = Json.parseToJsonElement(logLine).jsonObject["values"]!!.jsonObject
        val gameServer: GameServer = sdk.gameServer()
        assertEquals(key, valuesObject["key"]!!.jsonPrimitive.content)
        assertTrue(gameServer.objectMeta.annotationsMap.containsKey(METADATA_KEY_PREFIX + key))
        assertEquals(value, valuesObject["value"]!!.jsonPrimitive.content)
        assertTrue(gameServer.objectMeta.annotationsMap.containsValue(value))
    }

    @ParameterizedTest(name = "#annotation(\"{0}\", \"example\")")
    @ValueSource(strings = ["", "_", "ae-", "-ae"])
    @DisplayName("Should throw IAE on invalid annotation key")
    fun shouldThrowOnInvalidAnnotationKey(key: String?) = runTest {
        // when, then
        assertFailsWith<IllegalArgumentException> {
            sdk.annotation(key!!, "example")
        }
    }

    @Test
    @DisplayName("Should get GameServer")
    fun shouldGetGameServer() = runTest {
        // when
        val gameServer: GameServer = sdk.gameServer()

        // then
        assertNotNull(gameServer)
        assertEquals(gameServer.objectMeta.name, "local")
    }

    @Test
    @DisplayName("Should receive initial GameServer update")
    fun shouldReceiveInitialUpdate() = runTest {
        // when
        val updates: Flow<GameServer> = sdk.watchGameServer()

        // then
        updates.take(1).collect {
            assertEquals(it.objectMeta.name, "local")
        }
    }

    @ParameterizedTest(name = "{0} updates")
    @ValueSource(ints = [1, 2, 3, 4, 10])
    @DisplayName("Should receive GameServer updates")
    fun shouldReceiveUpdates(count: Int) = runTest {
        // given
        val labelKey = "valid_key"
        val labelValue = "valid_value"
        val updates: Flow<GameServer> = sdk.watchGameServer()

        // when, then
        var iteration = 0
        updates.take(count + 1).collectIndexed { key, value ->
            assertEquals(value.objectMeta.name, "local")
            val labelMap = value.objectMeta.labelsMap
            assertEquals(iteration + 1, labelMap.size)
            if (key < count) {
                sdk.label(labelKey + key, labelValue + key)
            } else {
                for (i in 0 until count) {
                    assertContains(labelMap, METADATA_KEY_PREFIX + labelKey + i)
                    assertContains(labelMap.values, labelValue + i)
                }
            }
            iteration++
        }
    }

    @Test
    @DisplayName("Close should be idempotent")
    fun closeShouldBeIdempotent() {
        // when
        sdk.close()

        // then
        sdk.close()
    }

    @Test
    @DisplayName("Should throw on any method if channel is closed")
    fun shouldThrowIfChannelIsClosed() = runTest {
        // given
        sdk.close()

        // then
        val exception = assertFailsWith<StatusException> {
            sdk.ready()
        }
        assertEquals(Status.UNAVAILABLE.code, exception.status.code)
        assertEquals("Channel shutdown invoked", exception.status.description)
    }

    @Test
    @DisplayName("Close should refresh interrupted flag")
    fun closeShouldBeInterruptable() {
        // given
        Thread.currentThread().interrupt()

        // when
        sdk.close()

        // then
        assertTrue(Thread.interrupted())
    }

    @Test
    @DisplayName("Close should force shutdown when graceful shutdown times out")
    fun closeShouldForceOnTimeout() {
        // setup
        val mockChannel = mockk<ManagedChannel>()
        every { mockChannel.shutdown() } returns mockChannel
        every { mockChannel.awaitTermination(any(), any()) } returns false
        every { mockChannel.shutdownNow() } returns mockChannel

        // given
        val sdk = GrpcAgonesSdk()
        val channelField = sdk::class.java.getDeclaredField("channel")
        channelField.isAccessible = true
        channelField.set(sdk, mockChannel)

        // when
        sdk.close()

        // then
        verify { mockChannel.shutdownNow() }
    }

    @Test
    @DisplayName("Should return default port when env var not set")
    fun shouldReturnDefaultPort() {
        withEnvironment(mapOf()) {
            // when
            val defaultPort: Int = GrpcAgonesSdk.AGONES_SDK_PORT

            // then
            assertEquals(GRPC_PORT, defaultPort)
        }
    }

    @Test
    @DisplayName("Should parse port from env var when set")
    fun shouldParsePortFromEnvVar() {
        withEnvironment("AGONES_SDK_GRPC_PORT", "12345") {
            // when
            val port: Int = GrpcAgonesSdk.AGONES_SDK_PORT

            // then
            assertEquals(12345, port)
        }
    }

    @Test
    @DisplayName("Should throw IAE when env var contains non-numeric value")
    fun shouldThrowWhenEnvVarContainsInvalidNumber() {
        withEnvironment("AGONES_SDK_GRPC_PORT", "not-a-number") {
            val exception = assertFailsWith<IllegalArgumentException> {
                GrpcAgonesSdk.AGONES_SDK_PORT
            }
            assertEquals(
                "The supplied environment variable for the port did not contain a valid number.",
                exception.message,
            )
        }
    }

    @Test
    @DisplayName("Should throw IAE when env var contains empty string")
    fun shouldThrowWhenEnvVarIsEmpty() {
        withEnvironment("AGONES_SDK_GRPC_PORT", "") {
            // when, then
            assertFailsWith<IllegalArgumentException> {
                GrpcAgonesSdk.AGONES_SDK_PORT
            }
        }
    }

    @Test
    @DisplayName("Should throw IAE when env var contains alphanumeric")
    fun shouldThrowWhenEnvVarContainsAlphanumeric() {
        withEnvironment("AGONES_SDK_GRPC_PORT", "123abc") {
            // when, then
            assertFailsWith<IllegalArgumentException> {
                GrpcAgonesSdk.AGONES_SDK_PORT
            }
        }
    }

    @Test
    @DisplayName("Should return valid Beta channel")
    fun shouldReturnBetaSdk() {
        // given
        val betaSdk: Beta = sdk.beta()

        // then
        assertNotNull(betaSdk)
    }

    @Test
    @DisplayName("Should return same Beta channel every time")
    fun shouldReturnSameBetaSdk() {
        // given
        val betaSdk1: Beta = sdk.beta()
        val betaSdk2: Beta = sdk.beta()

        // then
        assertEquals(betaSdk1, betaSdk2)
    }

    @Test
    @DisplayName("Should return valid Alpha channel")
    fun shouldReturnAlphaSdk() {
        // given
        val alphaSdk: Alpha = sdk.alpha()

        // then
        assertNotNull(alphaSdk)
    }

    @Test
    @DisplayName("Should return same Alpha channel every time")
    fun shouldReturnSameAlphaSdk() {
        // given
        val alphaSdk1: Alpha = sdk.alpha()
        val alphaSdk2: Alpha = sdk.alpha()

        // then
        assertEquals(alphaSdk1, alphaSdk2)
    }

    @Nested
    inner class StableTest {

        @Test
        @DisplayName("Should get counter count")
        fun shouldGetCounterCount() = runTest {
            // when, then
            assertEquals(1, sdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should not get unknown counter count")
        fun shouldNotGetUnknownCounterCount() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @ParameterizedTest(name = "#counterCount(\"rooms\", {0})")
        @ValueSource(longs = [3, 5, 7, 9])
        @DisplayName("Should set counter count")
        fun shouldSetCounterCount(count: Long) = runTest {
            // when
            sdk.counterCount("rooms", count)

            // then
            assertEquals(count, sdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on set unknown counter count")
        fun shouldThrowOnSetUnknownCounterCount() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should increment counter")
        fun shouldIncrementCounter() = runTest {
            // when, then
            assertEquals(1, sdk.counterCount("rooms"))
            sdk.incrementCounter("rooms")
            assertEquals(2, sdk.counterCount("rooms"))
            sdk.incrementCounter("rooms")
            assertEquals(3, sdk.counterCount("rooms"))
            sdk.incrementCounter("rooms")
            assertEquals(4, sdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on increment unknown counter")
        fun shouldThrowOnIncrementUnknownCounter() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on increment counter beyond capacity")
        fun shouldThrowOnIncrementCounterBeyondCapacity() = runTest {
            // given
            sdk.counterCapacity("rooms", 2)
            sdk.decrementCounter("rooms")

            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.incrementCounter("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should increment counter")
        fun shouldDecrementCounter() = runTest {
            // given
            sdk.counterCount("rooms", 10)

            // when, then
            assertEquals(10, sdk.counterCount("rooms"))
            sdk.decrementCounter("rooms")
            assertEquals(9, sdk.counterCount("rooms"))
            sdk.decrementCounter("rooms")
            assertEquals(8, sdk.counterCount("rooms"))
            sdk.decrementCounter("rooms")
            assertEquals(7, sdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on increment unknown counter")
        fun shouldThrowOnDecrementUnknownCounter() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCount("invalid", 7)
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on decrement counter below zero")
        fun shouldThrowOnDecrementCounterBelowZero() = runTest {
            // given
            sdk.decrementCounter("rooms")

            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.decrementCounter("rooms")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals(
                "out of range. Count must be within range [0,Capacity]. Found Count: -1, Capacity: 10",
                ex.description,
            )
        }

        @Test
        @DisplayName("Should get counter capacity")
        fun shouldGetCounterCapacity() = runTest {
            // when, then
            assertEquals(10, sdk.counterCapacity("rooms"))
        }

        @Test
        @DisplayName("Should not get unknown counter capacity")
        fun shouldThrowOnGetUnknownCounterCapacity() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCapacity("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @ParameterizedTest(name = "#counterCapacity(\"rooms\", {0})")
        @ValueSource(longs = [10, 15, 100, 1000, 10000])
        @DisplayName("Should set counter capacity")
        fun shouldSetCounterCapacity(capacity: Long) = runTest {
            // when
            sdk.counterCapacity("rooms", capacity)

            // then
            assertEquals(capacity, sdk.counterCapacity("rooms"))
        }

        @ParameterizedTest(name = "#counterCapacity(\"rooms\", {0})")
        @ValueSource(longs = [-1L, -100L, -1337L, -100000L])
        @DisplayName("Should throw on set negative counter capacity")
        fun shouldThrowOnSetNegativeCounterCapacity(capacity: Long) = runTest {
            // when, then
            val ex = assertFailsWith<IllegalArgumentException> {
                sdk.counterCapacity("rooms", capacity)
            }
            assertEquals("The supplied capacity '$capacity' is not positive!", ex.message)
        }

        @Test
        @DisplayName("Should throw on set unknown counter capacity")
        fun shouldThrowOnSetUnknownCounterCapacity() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.counterCapacity("invalid", 10)
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should get list size")
        fun shouldGetListSize() = runTest {
            // when, then
            assertEquals(3, sdk.listSize("players"))
        }

        @Test
        @DisplayName("Should not get unknown list size")
        fun shouldNotGetUnknownListSize() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.listSize("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should get list values")
        fun shouldGetListValues() = runTest {
            // when
            val values = sdk.listValues("players")
            // then
            assertNotNull(values)
            assertContains(values, "test0")
            assertContains(values, "test1")
            assertContains(values, "test2")
        }

        @Test
        @DisplayName("Should not get unknown list values")
        fun shouldNotGetUnknownListValues() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.listValues("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should contain list value")
        fun shouldContainListValue() = runTest {
            // when
            val contains = sdk.listContains("players", "test0")

            // then
            assertNotNull(contains)
            assertTrue(contains)
        }

        @Test
        @DisplayName("Should not contain missing list value")
        fun shouldNotContainMissingListValue() = runTest {
            // when
            val contains = sdk.listContains("players", "test4")

            // then
            assertNotNull(contains)
            assertFalse(contains)
        }

        @Test
        @DisplayName("Should not contain list value for unknown list")
        fun shouldNotContainListValueForUnknownList() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.listContains("invalid", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @ParameterizedTest(name = "#addListValue(\"players\", {0})")
        @ValueSource(strings = ["test3", "agones", "justchunks"])
        @DisplayName("Should add list value")
        fun shouldAddListValue(value: String) = runTest {
            // when
            sdk.addListValue("players", value)

            // then
            assertEquals(4, sdk.listSize("players"))
            val values = sdk.listValues("players")
            assertNotNull(values)
            assertContains(values, value)
        }

        @Test
        @DisplayName("Should not add existing list value")
        fun shouldThrowOnAddExistingListValue() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.addListValue("players", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("already exists. Value: test0 already in List: players", ex.description)
        }

        @Test
        @DisplayName("Should throw on add list value for unknown list")
        fun shouldThrowOnAddListValueForUnknownList() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.addListValue("invalid", "test")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on add list value for list at capacity")
        fun shouldThrowOnAddListValueForListAtCapacity() = runTest {
            // given
            sdk.listCapacity("players", 3)

            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.addListValue("players", "test3")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals(
                "out of range. No available capacity. Current Capacity: 3, List Size: 3",
                ex.description,
            )
        }

        @Test
        @DisplayName("Should remove list value")
        fun shouldRemoveListValue() = runTest {
            // when
            sdk.removeListValue("players", "test0")

            // then
            assertEquals(2, sdk.listSize("players"))
            val values = sdk.listValues("players")
            assertNotNull(values)
            assertFalse(values.contains("test0"))
        }

        @Test
        @DisplayName("Should not remove missing list value")
        fun shouldThrowOnRemoveMissingListValue() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.removeListValue("players", "test3")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. Value: test3 not found in List: players", ex.description)
        }

        @Test
        @DisplayName("Should throw on remove list value for unknown list")
        fun shouldThrowOnRemoveListValueForUnknownList() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.removeListValue("invalid", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should get list capacity")
        fun shouldGetListCapacity() = runTest {
            // when, then
            assertEquals(100, sdk.listCapacity("players"))
        }

        @Test
        @DisplayName("Should not get unknown list capacity")
        fun shouldNotGetUnknownListCapacity() = runTest {
            // when, then
            val ex = assertFailsWith<StatusException> {
                sdk.listCapacity("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @ParameterizedTest(name = "#listCapacity(\"players\", {0})")
        @ValueSource(longs = [0, 10, 15, 100])
        @DisplayName("Should set list capacity")
        fun shouldSetListCapacity(capacity: Long) = runTest {
            // when
            sdk.listCapacity("players", capacity)

            // then
            assertEquals(capacity, sdk.listCapacity("players"))
        }

        @ParameterizedTest(name = "#listCapacity(\"players\", {0})")
        @ValueSource(longs = [-1L, -100L, -1337L, -100000L])
        @DisplayName("Should throw on set negative list capacity")
        fun shouldThrowOnSetNegativeListCapacity(capacity: Long) = runTest {
            // when, then
            val ex = assertFailsWith<IllegalArgumentException> {
                sdk.listCapacity("players", capacity)
            }
            assertEquals("The supplied capacity '$capacity' is not positive!", ex.message)
        }
    }

    @Nested
    @Suppress("DEPRECATION")
    inner class BetaTest {

        @Test
        @DisplayName("Should get counter count")
        fun shouldGetCounterCount() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            assertEquals(1, betaSdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should not get unknown counter count")
        fun shouldNotGetUnknownCounterCount() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @ParameterizedTest(name = "#counterCount(\"rooms\", {0})")
        @ValueSource(longs = [3, 5, 7, 9])
        @DisplayName("Should set counter count")
        fun shouldSetCounterCount(count: Long) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            betaSdk.counterCount("rooms", count)

            // then
            assertEquals(count, betaSdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on set unknown counter count")
        fun shouldThrowOnSetUnknownCounterCount() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should increment counter")
        fun shouldIncrementCounter() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            assertEquals(1, betaSdk.counterCount("rooms"))
            betaSdk.incrementCounter("rooms")
            assertEquals(2, betaSdk.counterCount("rooms"))
            betaSdk.incrementCounter("rooms")
            assertEquals(3, betaSdk.counterCount("rooms"))
            betaSdk.incrementCounter("rooms")
            assertEquals(4, betaSdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on increment unknown counter")
        fun shouldThrowOnIncrementUnknownCounter() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCount("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on increment counter beyond capacity")
        fun shouldThrowOnIncrementCounterBeyondCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()
            betaSdk.counterCapacity("rooms", 2)
            betaSdk.decrementCounter("rooms")

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.incrementCounter("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should increment counter")
        fun shouldDecrementCounter() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()
            betaSdk.counterCount("rooms", 10)

            // when, then
            assertEquals(10, betaSdk.counterCount("rooms"))
            betaSdk.decrementCounter("rooms")
            assertEquals(9, betaSdk.counterCount("rooms"))
            betaSdk.decrementCounter("rooms")
            assertEquals(8, betaSdk.counterCount("rooms"))
            betaSdk.decrementCounter("rooms")
            assertEquals(7, betaSdk.counterCount("rooms"))
        }

        @Test
        @DisplayName("Should throw on increment unknown counter")
        fun shouldThrowOnDecrementUnknownCounter() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCount("invalid", 7)
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on decrement counter below zero")
        fun shouldThrowOnDecrementCounterBelowZero() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()
            betaSdk.decrementCounter("rooms")

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.decrementCounter("rooms")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals(
                "out of range. Count must be within range [0,Capacity]. Found Count: -1, Capacity: 10",
                ex.description,
            )
        }

        @Test
        @DisplayName("Should get counter capacity")
        fun shouldGetCounterCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            assertEquals(10, betaSdk.counterCapacity("rooms"))
        }

        @Test
        @DisplayName("Should not get unknown counter capacity")
        fun shouldThrowOnGetUnknownCounterCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCapacity("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @ParameterizedTest(name = "#counterCapacity(\"rooms\", {0})")
        @ValueSource(longs = [10, 15, 100, 1000, 10000])
        @DisplayName("Should set counter capacity")
        fun shouldSetCounterCapacity(capacity: Long) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            betaSdk.counterCapacity("rooms", capacity)

            // then
            assertEquals(capacity, betaSdk.counterCapacity("rooms"))
        }

        @ParameterizedTest(name = "#counterCapacity(\"rooms\", {0})")
        @ValueSource(longs = [-1L, -100L, -1337L, -100000L])
        @DisplayName("Should throw on set negative counter capacity")
        fun shouldThrowOnSetNegativeCounterCapacity(capacity: Long) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<IllegalArgumentException> {
                betaSdk.counterCapacity("rooms", capacity)
            }
            assertEquals("The supplied capacity '$capacity' is not positive!", ex.message)
        }

        @Test
        @DisplayName("Should throw on set unknown counter capacity")
        fun shouldThrowOnSetUnknownCounterCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.counterCapacity("invalid", 10)
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid Counter not found", ex.description)
        }

        @Test
        @DisplayName("Should get list size")
        fun shouldGetListSize() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            assertEquals(3, betaSdk.listSize("players"))
        }

        @Test
        @DisplayName("Should not get unknown list size")
        fun shouldNotGetUnknownListSize() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.listSize("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should get list values")
        fun shouldGetListValues() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            val values = betaSdk.listValues("players")
            // then
            assertNotNull(values)
            assertContains(values, "test0")
            assertContains(values, "test1")
            assertContains(values, "test2")
        }

        @Test
        @DisplayName("Should not get unknown list values")
        fun shouldNotGetUnknownListValues() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.listValues("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should contain list value")
        fun shouldContainListValue() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            val contains = betaSdk.listContains("players", "test0")

            // then
            assertNotNull(contains)
            assertTrue(contains)
        }

        @Test
        @DisplayName("Should not contain missing list value")
        fun shouldNotContainMissingListValue() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            val contains = betaSdk.listContains("players", "test4")

            // then
            assertNotNull(contains)
            assertFalse(contains)
        }

        @Test
        @DisplayName("Should not contain list value for unknown list")
        fun shouldNotContainListValueForUnknownList() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.listContains("invalid", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @ParameterizedTest(name = "#addListValue(\"players\", {0})")
        @ValueSource(strings = ["test3", "agones", "justchunks"])
        @DisplayName("Should add list value")
        fun shouldAddListValue(value: String) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            betaSdk.addListValue("players", value)

            // then
            assertEquals(4, betaSdk.listSize("players"))
            val values = betaSdk.listValues("players")
            assertNotNull(values)
            assertContains(values, value)
        }

        @Test
        @DisplayName("Should not add existing list value")
        fun shouldThrowOnAddExistingListValue() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.addListValue("players", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("already exists. Value: test0 already in List: players", ex.description)
        }

        @Test
        @DisplayName("Should throw on add list value for unknown list")
        fun shouldThrowOnAddListValueForUnknownList() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.addListValue("invalid", "test")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should throw on add list value for list at capacity")
        fun shouldThrowOnAddListValueForListAtCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()
            betaSdk.listCapacity("players", 3)

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.addListValue("players", "test3")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals(
                "out of range. No available capacity. Current Capacity: 3, List Size: 3",
                ex.description,
            )
        }

        @Test
        @DisplayName("Should remove list value")
        fun shouldRemoveListValue() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            betaSdk.removeListValue("players", "test0")

            // then
            assertEquals(2, betaSdk.listSize("players"))
            val values = betaSdk.listValues("players")
            assertNotNull(values)
            assertFalse(values.contains("test0"))
        }

        @Test
        @DisplayName("Should not remove missing list value")
        fun shouldThrowOnRemoveMissingListValue() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.removeListValue("players", "test3")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. Value: test3 not found in List: players", ex.description)
        }

        @Test
        @DisplayName("Should throw on remove list value for unknown list")
        fun shouldThrowOnRemoveListValueForUnknownList() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.removeListValue("invalid", "test0")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @Test
        @DisplayName("Should get list capacity")
        fun shouldGetListCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            assertEquals(100, betaSdk.listCapacity("players"))
        }

        @Test
        @DisplayName("Should not get unknown list capacity")
        fun shouldNotGetUnknownListCapacity() = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<StatusException> {
                betaSdk.listCapacity("invalid")
            }
            assertEquals(Status.Code.UNKNOWN, ex.status.code)
            assertEquals("not found. invalid List not found", ex.description)
        }

        @ParameterizedTest(name = "#listCapacity(\"players\", {0})")
        @ValueSource(longs = [0, 10, 15, 100])
        @DisplayName("Should set list capacity")
        fun shouldSetListCapacity(capacity: Long) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when
            betaSdk.listCapacity("players", capacity)

            // then
            assertEquals(capacity, betaSdk.listCapacity("players"))
        }

        @ParameterizedTest(name = "#listCapacity(\"players\", {0})")
        @ValueSource(longs = [-1L, -100L, -1337L, -100000L])
        @DisplayName("Should throw on set negative list capacity")
        fun shouldThrowOnSetNegativeListCapacity(capacity: Long) = runTest {
            // given
            val betaSdk: Beta = sdk.beta()

            // when, then
            val ex = assertFailsWith<IllegalArgumentException> {
                betaSdk.listCapacity("players", capacity)
            }
            assertEquals("The supplied capacity '$capacity' is not positive!", ex.message)
        }
    }

    private fun containsLogLine(logMessagePart: String, waitMs: Long = 0, count: Int = 1): Boolean =
        getLogLines(logMessagePart, waitMs, count).size == count

    private fun getLogLines(logMessagePart: String, waitMs: Long = 0, count: Int = 1): List<String> {
        // wait for the log line to appear if there is any wait time specified
        if (waitMs > 0) {
            logConsumer.waitUntil(
                { it.utf8String.contains(logMessagePart) },
                waitMs,
                TimeUnit.MILLISECONDS,
                count,
            )
        }

        // collect all
        val result = mutableListOf<String>()
        for (line in sdkContainer.logs.split("\\n".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()) {
            if (line.contains(logMessagePart)) {
                result.add(line)
            }
        }
        return result
    }

    /** The error description without the prefix that the local SDK server adds. */
    private val StatusException.description: String?
        get() = status.description?.removePrefix(SDK_ERROR_PREFIX)

    companion object {
        private const val GRPC_PORT = 9357
        private const val HTTP_PORT = 9358
        private const val WAIT_TIMEOUT_MILLIS = 7500L

        /** The prefix that the local SDK server adds to all error descriptions. */
        private const val SDK_ERROR_PREFIX = "agones.dev/agones/pkg/sdkserver.LocalSDKServer: "
    }
}
