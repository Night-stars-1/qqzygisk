package com.qm.qqzygisk.hook.app

import com.v7878.dex.Opcode
import com.v7878.dex.ReadOptions
import com.v7878.dex.immutable.FieldId
import com.v7878.dex.immutable.MethodId
import com.v7878.dex.immutable.MethodImplementation
import com.v7878.dex.immutable.TypeId
import com.v7878.dex.immutable.bytecode.Instruction22c
import com.v7878.dex.immutable.bytecode.iface.SingleReferenceInstruction
import com.v7878.dex.io.RandomInput
import com.v7878.dex.raw.DexReader
import com.v7878.foreign.MemorySegment
import com.v7878.foreign.ValueLayout.JAVA_BYTE
import com.v7878.unsafe.DexFileUtils
import com.v7878.unsafe.VM
import com.v7878.vmtools.DexFileDump
import java.lang.reflect.Executable
import java.nio.ByteOrder

/**
 * 反射筛选后只读候选类的方法体。沿实际 Class 取索引，避免在 QQ 主线程解压整个 APK，
 * 也不把跨版本的混淆名或反射枚举顺序当作方法用途。定位结束后仅保留反射目标。
 */
internal class QQMethodCode(type: Class<*>) {
    private val definition = run {
        val dex = DexFileUtils.getDexFileStruct(type)
        val data = DexFileDump.getDexFileData(dex)
        // Compact DEX 的类表和共享数据区分开存放。普通 DEX 的两者共用一个区域。
        val input = if (DexFileDump.isCompactDex(dex)) Input(DexFileDump.getDexFile(dex), data) else Input(data)
        val reader = DexReader(
            ReadOptions.defaultOptions().withDebugInfo(false),
            input,
            DexFileDump.getHeaderOffset(dex),
        )
        reader.classes[VM.getDexClassDefIndex(type)].also {
            check(it.type == TypeId.of(type)) { "QQ 方法所属类不匹配: ${type.name}" }
        }
    }

    fun body(method: Executable): MethodImplementation {
        val id = MethodId.of(method)
        require(definition.type == id.declaringClass)
        // DexFile 1.4 的 findMethod 会用 static 搜索构造器，直接按名称和完整原型匹配。
        return definition.methods.single { it.name == id.name && it.proto == id.proto }.implementation
            ?: error("QQ 方法没有可读实现: $method")
    }

    fun references(method: Executable): List<Any> =
        body(method).instructions.mapNotNull { (it as? SingleReferenceInstruction)?.reference1 }

    fun instanceFields(method: Executable, vararg opcodes: Opcode): Sequence<FieldId> =
        body(method).instructions.asSequence().filterIsInstance<Instruction22c>()
            .filter { it.opcode in opcodes }
            .mapNotNull { it.reference1 as? FieldId }

    /** 只读加载器持有的内存段，避免依赖 Android 私有的 DirectByteBuffer 实现。 */
    private class Input(
        private var segment: MemorySegment,
        private var sharedData: MemorySegment? = null,
        private var offset: Int = 0,
        private var order: ByteOrder = ByteOrder.LITTLE_ENDIAN,
    ) : RandomInput {
        override fun getByteOrder(): ByteOrder = order
        override fun setByteOrder(order: ByteOrder) { this.order = order }
        override fun size() = Math.toIntExact(segment.byteSize())
        override fun position() = offset
        override fun position(value: Int) { offset = value }
        override fun readByte() = segment.get(JAVA_BYTE, (offset++).toLong())
        override fun duplicateAt(position: Int) = Input(segment, sharedData, position, order)
        override fun markAsStart() = apply {
            segment = sharedData ?: segment.asSlice(offset.toLong())
            sharedData = null
            offset = 0
        }
    }
}
