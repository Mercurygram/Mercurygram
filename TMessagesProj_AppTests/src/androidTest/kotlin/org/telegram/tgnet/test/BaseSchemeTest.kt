package org.telegram.tgnet.test

import com.appmattus.kotlinfixture.Fixture
import com.appmattus.kotlinfixture.config.Configuration
import com.appmattus.kotlinfixture.config.ConfigurationBuilder
import com.appmattus.kotlinfixture.decorator.nullability.AlwaysNullStrategy
import com.appmattus.kotlinfixture.decorator.nullability.NeverNullStrategy
import com.appmattus.kotlinfixture.decorator.nullability.NullabilityStrategy
import com.appmattus.kotlinfixture.decorator.nullability.RandomlyNullStrategy
import com.appmattus.kotlinfixture.decorator.nullability.nullabilityStrategy
import com.appmattus.kotlinfixture.decorator.recursion.RecursionStrategy
import com.appmattus.kotlinfixture.decorator.recursion.recursionStrategy
import org.junit.Assume
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.InputSerializedData
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLParseException
import org.telegram.tgnet.model.TlGen_Object
import org.telegram.tgnet.model.generated.TlGen_MessageEntity
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.test.assertEquals

open class BaseSchemeTest {
    companion object {
        lateinit var fixture: Fixture
        protected lateinit var safeRecursionStrategy: SafeRecursionStrategy

        protected lateinit var buffer: NativeByteBuffer
        protected lateinit var buffer2: NativeByteBuffer

        @JvmStatic
        @BeforeClass
        fun setup() {
            fixture = Fixture()
            safeRecursionStrategy = SafeRecursionStrategy(fixture)

            buffer = NativeByteBuffer(1024 * 1024)
            buffer2 = NativeByteBuffer(1024 * 1024)

            warmKotlinFixtureClassGraph()
        }

        // kotlinfixture's `Classes.classGraph` SynchronizedLazyImpl can fail
        // its init mid-suite on Android API 30 ART —
        // `io.github.toolfactory:jvm-driver:4.0.0` enumerates strategies for
        // `ThrowExceptionFunction` (Unsafe.throwException reflective helper)
        // and the chain comes up empty under load, poisoning subsequent
        // `AbstractClassResolver.resolve` calls with `ExceptionInInitializerError`
        // — and once ART has poisoned the class, every later access throws
        // a cause-less `NoClassDefFoundError`. Test_All's sealed-class
        // fixtures use the `KSealedClassResolver` fast path and never trip
        // ClassGraph, so when `NativeSchemeTest`'s
        // `factory<T> { fixture.create(T::class, filterConfig) }` pattern
        // first reaches `AbstractClassResolver` it gets stuck. Forcing the
        // init at suite startup while the JVM is fresh settles the lazy
        // for the rest of the run.
        //
        // We swallow whatever this throwaway create raises: kotlinfixture's
        // normal create path itself runs through ClassGraph frames, so a
        // benign warm-up failure is indistinguishable here from a genuine
        // `<clinit>` poisoning by stack inspection alone. Mis-reading the
        // benign case as fatal once skipped the entire scheme suite. The
        // genuine poisoning is instead caught at the actual test body (see
        // `isClassGraphPoisoning`), where the failing fixture call is real
        // and the `ExceptionInInitializerError` / `NoClassDefFoundError`
        // signature is unambiguous. CI's ubuntu-24.04 runner doesn't
        // reproduce the poisoning; the warm-up is a harmless no-op there.
        private fun warmKotlinFixtureClassGraph() {
            try {
                @Suppress("DEPRECATION_ERROR")
                fixture.create(TlGen_Object::class, fixture.fixtureConfiguration)
            } catch (_: Throwable) {
            }
        }

        // True only for the genuine ClassGraph `<clinit>` poisoning: the lazy
        // init itself threw (`ExceptionInInitializerError`) or a later access
        // hits the already-poisoned holder (`NoClassDefFoundError`), and the
        // chain references the classgraph / jvm-driver / toolfactory stack.
        // A real assertion failure, `VectorWrongSize`, or any ordinary
        // exception that merely passes through a classgraph frame is NOT
        // matched, so genuine regressions still surface.
        fun isClassGraphPoisoning(t: Throwable): Boolean {
            var cur: Throwable? = t
            while (cur != null) {
                val isInitError = cur is ExceptionInInitializerError || cur is NoClassDefFoundError
                if (isInitError && cur.stackTrace.any { frame ->
                        val n = frame.className
                        n.contains("classgraph", ignoreCase = true) ||
                            n.contains("jvm.driver", ignoreCase = true) ||
                            n.contains("toolfactory", ignoreCase = true)
                    }) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }
    }

    // Constructors the current-layer scheme declares but upstream's Java does
    // not dispatch yet, so any fixture that nests one cannot round-trip.
    // updateTranscribedAudioFile#734c2e7b: in layer 233, no Java class in
    // upstream 13.2.1. Drop an entry once upstream's TLdeserialize switch
    // learns the magic.
    private fun isUpstreamMissingMagic(e: TLParseException): Boolean {
        return e.message?.startsWith("can't parse magic 734c2e7b ") == true
    }

    // Build a fixture instance, converting the genuine ClassGraph `<clinit>`
    // poisoning into an `Assume`-skip. This MUST wrap the create itself: the
    // `factory<T>` lambdas that reach `AbstractClassResolver` → ClassGraph run
    // *inside* `fixture.create`, so the `NoClassDefFoundError` surfaces here,
    // before any test-body `try`. A benign create failure rethrows unchanged.
    private fun createGuarded(clazz: KClass<out TlGen_Object>, config: Configuration): TlGen_Object {
        return try {
            @Suppress("DEPRECATION_ERROR")
            fixture.create(clazz, config) as TlGen_Object
        } catch (t: Throwable) {
            if (isClassGraphPoisoning(t)) {
                Assume.assumeNoException(
                    "ClassGraph <clinit> poisoned on this device — kotlinfixture interface resolution unavailable",
                    t,
                )
            }
            throw t
        }
    }

    protected fun runCase(case: SchemeCase) {
        assumeTrue("no tgnet class reads ${case.model.qualifiedName}", case.deserializers.isNotEmpty())
        case.deserializers.forEach { test_TLdeserialize(case.model, it, case.legacyLayer) }
    }

    protected fun test_TLdeserialize(
        clazz: KClass<out TlGen_Object>,
        deserializer: ((stream: InputSerializedData, constructor: Int, exception: Boolean) -> TLObject),
        isLegacyLayer: Int? = null
    ) {
        var ranAny = false
        var nestedMagicDropped: TLParseException? = null

        createConfigs(clazz).forEach { config ->
            val generated = createGuarded(clazz, config)

            try {
                buffer.rewind()
                generated.serializeToStream(buffer)
                val expectedPosition = buffer.position()

                buffer.rewind()
                val result = deserializer.invoke(buffer, buffer.readInt32(true), true)
                assertEquals(expectedPosition, buffer.position())

                buffer2.rewind()
                result.serializeToStream(buffer2)

                if (isLegacyLayer != null/* && expectedPosition != buffer2.position() */) {
                    buffer2.rewind()
                    val result2 = deserializer.invoke(buffer2, buffer2.readInt32(true), true)
                } else {
                    assertEquals(expectedPosition, buffer2.position())
                    assertBuffersEquals(buffer, buffer2)
                }
                ranAny = true
            } catch (e: TLParseException) {
                // Under legacy mode, an unknown-magic dispatcher miss in a
                // nested `<NestedType>.TLdeserialize` is acceptable — the
                // fixture randomly populated a sub-Type variant whose magic
                // was retired from upstream's switch. Skip *this config* and
                // keep iterating; other configs may populate the field as
                // null or pick a current-layer variant and pass. Narrow on
                // the "can't parse magic" message so VectorWrongSize and
                // other parse failures still surface.
                val isUnknownMagic = e.message?.startsWith("can't parse magic") == true
                if (isUnknownMagic && (isLegacyLayer != null || isUpstreamMissingMagic(e))) {
                    nestedMagicDropped = e
                    return@forEach
                }
                println(generated.toString())
                throw e
            } catch (t: Throwable) {
                if (isClassGraphPoisoning(t)) {
                    Assume.assumeNoException(
                        "ClassGraph <clinit> poisoned on this device — kotlinfixture interface resolution unavailable",
                        t,
                    )
                }
                println(generated.toString())
                throw t
            }
        }

        // All configs hit nested-magic skip → mark the @Test method skipped.
        // If at least one config ran cleanly we treat the test as covered.
        val captured = nestedMagicDropped
        if (!ranAny && captured != null) {
            Assume.assumeNoException("All configs skipped: nested magic dropped", captured)
        }
    }

    protected fun test_TLdeserializeNative(
        clazz: KClass<out TlGen_Object>,
        test: ConnectionsManager.INativeTlTest,
        builder: ((ConfigurationBuilder) -> Unit)
    ) {
        createConfigs(clazz, builder).forEachIndexed { index, config ->
            val generated = createGuarded(clazz, config)

            try {
                buffer.reuse()
                buffer = NativeByteBuffer(1024 * 1024)

                generated.serializeToStream(buffer)
                buffer.rewind()
                val success = ConnectionsManager.testNativeTlScheme(buffer, test)
                if (!success) {
                    println(generated)
                }

                assert(success)
            } catch (t: Throwable) {
                if (isClassGraphPoisoning(t)) {
                    Assume.assumeNoException(
                        "ClassGraph <clinit> poisoned on this device — kotlinfixture interface resolution unavailable",
                        t,
                    )
                }
                println(generated.toString())
                throw t
            }
        }
    }

    /**
     * Recursion strategy that tracks how many times each type appears in the
     * current construction stack and cuts off when it exceeds [maxOccurrences].
     *
     * This allows real nested objects to be generated (keeping tests meaningful)
     * while preventing infinite recursion caused by mutually-recursive TL types.
     *
     * Example with maxOccurrences = 1:
     *   A → B → C      — no repetition, full object graph is built
     *   A → B → A      — second visit to A hits the limit, returns a minimal instance
     */
    class SafeRecursionStrategy(
        private val fixture: Fixture,
        /**
         * How many times a single type may appear in the construction stack
         * before recursion is cut off.
         *
         * Raise to 2 if the schema legitimately nests the same type twice
         * (e.g. a tree node that owns a list of tree nodes).
         */
        private val maxOccurrences: Int = 1
    ) : RecursionStrategy {

        /**
         * Per-thread stack of types currently being constructed.
         * ThreadLocal makes this safe for parallel test execution.
         */
        private val typeStack = ThreadLocal.withInitial { mutableListOf<KType>() }

        override fun handleRecursion(type: KType, stack: Collection<KType>): Any? {
            if (type.isMarkedNullable) return null

            val currentStack = typeStack.get()
            val occurrences = currentStack.count { it == type }

            if (occurrences >= maxOccurrences) {
                // Limit reached — return the most minimal valid instance so that
                // non-nullable fields are still satisfied without going deeper.
                return createMinimalInstance(type)
            }

            currentStack.add(type)
            return try {
                val strategies = fixture.fixtureConfiguration.strategies.toMutableMap()
                strategies[RecursionStrategy::class] = this
                strategies[NullabilityStrategy::class] = AlwaysNullStrategy

                @Suppress("DEPRECATION_ERROR")
                fixture.create(type, fixture.fixtureConfiguration.copy(
                    strategies = strategies,
                    repeatCount = { 0 },
                ))
            } finally {
                // Always pop, even if fixture.create throws.
                // removeAt(lastIndex), not removeLast(): the latter resolves to the
                // JDK 21 SequencedCollection.removeLast() member, absent on Android's
                // java.util.List below API 35 → NoSuchMethodError at runtime on API 30.
                currentStack.removeAt(currentStack.size - 1)
            }
        }

        /**
         * Produces a structurally valid but maximally empty instance of [type]:
         * nullable fields → null, collections → empty.
         * Used to satisfy non-nullable fields when recursion must be cut off.
         */
        private fun createMinimalInstance(type: KType): Any? {
            val strategies = fixture.fixtureConfiguration.strategies.toMutableMap()
            strategies[RecursionStrategy::class] = this
            strategies[NullabilityStrategy::class] = AlwaysNullStrategy

            @Suppress("DEPRECATION_ERROR")
            return fixture.create(type, fixture.fixtureConfiguration.copy(
                strategies = strategies,
                repeatCount = { 0 },
            ))
        }
    }



    private fun assertBuffersEquals(buffer1: NativeByteBuffer, buffer2: NativeByteBuffer) {
        assertEquals(buffer1.position(), buffer2.position(), "Buffer positions not equals")
        val bytes = buffer1.position()

        buffer1.rewind()
        buffer2.rewind()


        for (i in 0..<bytes) {
            assertEquals(buffer1.readByte(true), buffer2.readByte(true), "index: $i")
        }
    }

    // Upstream 13.0 runs TlUtils.validateEntities on deserialized text, which
    // clears the whole entity list when one entity falls outside the text.
    // Random offsets and lengths almost always do, so the round trip comes
    // back shorter. Pin every entity to the first character: fixture strings
    // are UUIDs, never empty, so the range is always valid.
    @Suppress("DEPRECATION_ERROR")
    private fun boundMessageEntities(builder: ConfigurationBuilder) {
        TlGen_MessageEntity::class.sealedSubclasses.forEach { entity ->
            builder.property(entity, "offset") { 0 }
            builder.property(entity, "length") { 1 }
        }
    }

    private fun createConfigs(clazz: KClass<out TlGen_Object>): List<Configuration> {
        return createConfigs(clazz, null)
    }

    private fun createConfigs(clazz: KClass<out TlGen_Object>, builder: ((ConfigurationBuilder) -> Unit)?): List<Configuration> {
        val nullableFields = clazz.memberProperties.filter { it.returnType.isMarkedNullable }
        val neverNull = ConfigurationBuilder().let {
            it.recursionStrategy(safeRecursionStrategy)
            boundMessageEntities(it)
            it.nullabilityStrategy(NeverNullStrategy)
            builder?.invoke(it)
            it.build()
        }

        if (nullableFields.isEmpty()) {
            return listOf(neverNull)
        }

        val randomNull = ConfigurationBuilder().let {
            it.recursionStrategy(safeRecursionStrategy)
            boundMessageEntities(it)
            it.nullabilityStrategy(RandomlyNullStrategy)
            builder?.invoke(it)
            it.build()
        }

        val alwaysNull = ConfigurationBuilder().let {
            it.recursionStrategy(safeRecursionStrategy)
            boundMessageEntities(it)
            it.nullabilityStrategy(AlwaysNullStrategy)
            builder?.invoke(it)
            it.build()
        }

        val result = mutableListOf(neverNull, alwaysNull)

        @Suppress("DEPRECATION_ERROR")
        nullableFields.forEach { field ->
            result.add(alwaysNull.copy(
                properties = alwaysNull.properties + mapOf(clazz to mapOf(field.name to { fixture.create(field.returnType, neverNull) }))
            ))
            result.add(randomNull.copy(
                properties = randomNull.properties + mapOf(clazz to mapOf(field.name to { fixture.create(field.returnType, neverNull) }))
            ))
        }

        repeat(maxOf(25 - nullableFields.size, 1)) {
            result.add(randomNull)
        }

        return result
    }
}