package automix

import net.bytebuddy.jar.asm.ClassReader
import net.bytebuddy.jar.asm.ClassVisitor
import net.bytebuddy.jar.asm.MethodVisitor
import net.bytebuddy.jar.asm.Opcodes
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

internal class HostLiveSessionTargets(symbols: HostSymbols) {
    val installEffects: Method
    val updateEffects: Method
    val updateSessionIndex: Int
    val cleanup: Method
    val bassBridgeField: Field
    val bassSetFx: Method
    val bassSetFxParameters: Method
    val bassRemoveFx: Method
    val sessionPlan: Method
    val sessionProcessingState: Method
    val sessionOutgoingStream: Method
    val sessionIncomingStream: Method
    val channelHandle: Method
    private val tempoFlags: List<Field>?
    val supportsTempo get() = tempoFlags != null

    // Advice still runs when Pisces returns early because the start is held or cancelled.
    // Bind the atomics once so the mixer callback needs no additional reflection.
    fun tempoActive(session: Any): (() -> Boolean)? {
        val fields = tempoFlags ?: return null
        val flags = runCatching { fields.map { it.get(session) as AtomicBoolean } }.getOrNull() ?: return null
        val (started, finished, cancelled, cleaning) = flags
        return { started.get() && !finished.get() && !cancelled.get() && !cleaning.get() }
    }

    init {
        val engine = symbols.named("com.xuncorp.pisces.automix.AutomixExecutionEngine")
        val planType = symbols.named("com.xuncorp.spc.morvanium.automix.MorvaniumTransitionPlan")

        val install = engine.method("实播效果挂载") {
            !it.isStatic && it.symbol.returns == "Z" && it.symbol.arguments.size == 1 &&
                "Failed to create Morvanium processing effect" in it.strings
        }
        val sessionOwner = install.symbol.arguments[0].removePrefix("L").removeSuffix(";")
        val sessionType = symbols.actual(sessionOwner)

        val cleanupMethod = engine.method("实播效果清理") {
            it.isPublic && !it.isStatic && it.symbol.returns == "V" && it.symbol.arguments.size == 4 &&
                "outgoing low-shelf" in it.strings && "incoming echo" in it.strings
        }
        val processingStateDescriptor = cleanupMethod.symbol.arguments[0]
        val streamDescriptor = cleanupMethod.symbol.arguments[1]
        check(cleanupMethod.symbol.arguments[2] == streamDescriptor) { "宿主清理流参数类型不一致" }

        val updateMethod = engine.method("实播效果逐帧更新") {
            it.isStatic && it.symbol.returns == "Lkotlin/Unit;" &&
                it.symbol.arguments.take(2).toSet() == setOf("Ljava/util/List;", sessionType.descriptor) &&
                it.symbol.arguments.drop(2) == listOf(engine.descriptor, "D", "D", "D")
        }

        // Verify the prepared session's constructor order and cross-check both cancellation
        // flags against the getters used by the host's own effect update guard.
        tempoFlags = runCatching {
            check(sessionType.owner == symbols.named("com.xuncorp.pisces.automix.PreparedAutomix").owner)
            val names = listOf("nativeTransitionStarted", "completionReached", "cancelled", "cleanupStarted")
            val properties = sessionType.original.takeWhile { it != "<init>" }.filter { it.firstOrNull()?.isLowerCase() == true }
            val first = properties.indexOf(names.first())
            check(first >= 0 && properties.drop(first).take(names.size) == names)
            val constructor = sessionType.methods.single {
                it.symbol.name == "<init>" && it.writes.count { field -> field.owner == sessionOwner } >= properties.size
            }
            val fields = constructor.writes.filter { it.owner == sessionOwner }.drop(first).take(names.size)
            check(fields.all { it.descriptor == "Ljava/util/concurrent/atomic/AtomicBoolean;" })
            val guards = updateMethod.calls.filter { it.owner == sessionOwner }
                .flatMap { symbols.body(it)?.reads.orEmpty() }
            check(guards.containsAll(fields.takeLast(2)))
            fields.map(symbols::field)
        }.getOrNull()

        val setFxSymbol = install.calls.filter { it.descriptor == "(III)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 设置 FX")
        val bassBridgeOwner = setFxSymbol.owner
        val bassBridgeDesc = "L$bassBridgeOwner;"

        val bridgeFieldSymbol = install.reads.filter { it.owner == engine.owner && it.descriptor == bassBridgeDesc }
            .distinct().uniqueHost("BASS 桥接字段")
        val setFxParamSymbol = engine.methods.flatMap { it.calls }
            .filter { it.owner == bassBridgeOwner && it.descriptor == "(ILjava/lang/Object;)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 更新 FX 参数")
        val removeFxSymbol = engine.methods.flatMap { it.calls }
            .filter { it.owner == bassBridgeOwner && it.descriptor == "(II)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 移除 FX")
        val handleSymbol = install.calls
            .filter { it.descriptor == "()I" && !it.owner.startsWith("java/") && it.name != "ordinal" && it.name != "hashCode" }
            .distinct().uniqueHost("BASS 通道句柄")

        val planGetter = sessionType.method("会话过渡计划") {
            it.isPublic && !it.isStatic && it.symbol.descriptor == "()${planType.descriptor}"
        }.symbol
        val stateGetter = sessionType.method("会话处理状态") {
            it.isPublic && !it.isStatic && it.symbol.descriptor == "()$processingStateDescriptor"
        }.symbol
        // In installEffects, tableswitch case 1 fetches outgoingStream and case 2 fetches incomingStream.
        val streamGetters = install.calls
            .filter { it.owner == sessionType.owner && it.descriptor == "()$streamDescriptor" }
            .distinct()
        check(streamGetters.size == 2) { "会话双轨流访问器数量异常 · ${streamGetters.size}" }

        installEffects = symbols.method(install.symbol)
        updateEffects = symbols.method(updateMethod.symbol)
        cleanup = symbols.method(cleanupMethod.symbol)
        bassBridgeField = symbols.field(bridgeFieldSymbol)
        bassSetFx = symbols.method(setFxSymbol)
        bassSetFxParameters = symbols.method(setFxParamSymbol)
        bassRemoveFx = symbols.method(removeFxSymbol)
        sessionPlan = symbols.method(planGetter)
        sessionProcessingState = symbols.method(stateGetter)
        sessionOutgoingStream = symbols.method(streamGetters[0])
        sessionIncomingStream = symbols.method(streamGetters[1])
        channelHandle = symbols.method(handleSymbol)
        updateSessionIndex = updateMethod.symbol.arguments.indexOf(sessionType.descriptor)
    }
}

internal class HostLiveFxTargets(symbols: HostSymbols) {
    val lowPassParameters: Method
    val session: Result<HostLiveSessionTargets> = runCatching { HostLiveSessionTargets(symbols) }

    init {
        val engine = symbols.named("com.xuncorp.pisces.automix.AutomixExecutionEngine")
        val candidates = mutableListOf<HostSymbol>()
        val bytecode = checkNotNull(symbols.resolve(engine).getResourceAsStream("/${engine.owner}.class")) {
            "无法读取宿主滤波参数实现"
        }
        bytecode.use {
            ClassReader(it).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?
                ): MethodVisitor? {
                    val privateStatic = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC
                    if (access and privateStatic != privateStatic || descriptor != "(D)Ljava/lang/Object;") return null
                    return object : MethodVisitor(Opcodes.ASM9) {
                        private val constants = mutableSetOf<Float>()
                        private var returnsPointer = false

                        override fun visitLdcInsn(value: Any) {
                            if (value is Float) constants += value
                        }

                        override fun visitMethodInsn(opcode: Int, owner: String, name: String,
                                                     descriptor: String, isInterface: Boolean) {
                            if (owner.startsWith("com/xuncorp/pisces/data/") &&
                                descriptor.endsWith(")Lcom/sun/jna/Pointer;")) returnsPointer = true
                        }

                        override fun visitEnd() {
                            // Newer hosts set the resonance in the parameter builder.
                            if (400f in constants && 18_000f in constants && returnsPointer) {
                                candidates += HostSymbol(engine.owner, name, descriptor)
                            }
                        }
                    }
                }
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        lowPassParameters = symbols.method(candidates.uniqueHost("宿主低通滤波参数"))
    }
}
