package com.example.engine.vm

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/**
 * Pure-Kotlin Java .class (0xCAFEBABE) bytecode parser for CLDC 1.1 / MIDP 2.0 JAR archives.
 * Parses constant pools, interfaces, fields, methods, Code attributes, and exception tables.
 */
data class ResolvedMember(
    val owner: String,
    val name: String,
    val descriptor: String,
    val fieldKey: String,
    val paramTypes: List<Char>,
    val argCount: Int,
    val isVoidReturn: Boolean
) {
    @Volatile
    var ownerInitialized: Boolean = false
}

data class ParsedClassFile(
    val thisClassName: String,
    val superClassName: String?,
    val interfaces: List<String>,
    val constantPool: Array<CpEntry?>,
    val fields: List<ParsedField>,
    val methods: List<ParsedMethod>
) {
    private val methodBySig: HashMap<String, ParsedMethod> = HashMap<String, ParsedMethod>(methods.size * 2).apply {
        for (m in methods) {
            put("${m.name}${m.descriptor}", m)
        }
    }

    val resolvedMembers: Array<ResolvedMember?> = arrayOfNulls(constantPool.size)
    val resolvedClassNames: Array<String?> = arrayOfNulls(constantPool.size)
    val resolvedLdcs: Array<Any?> = arrayOfNulls(constantPool.size)

    init {
        for (idx in 1 until constantPool.size) {
            when (val entry = constantPool[idx]) {
                is CpEntry.ClassRef -> {
                    val utf = (constantPool.getOrNull(entry.nameIndex) as? CpEntry.Utf8)?.value
                    resolvedClassNames[idx] = utf
                    if (utf != null) resolvedLdcs[idx] = VmClassToken(utf)
                }
                is CpEntry.IntVal -> resolvedLdcs[idx] = entry.value
                is CpEntry.FloatVal -> resolvedLdcs[idx] = entry.value
                is CpEntry.LongVal -> resolvedLdcs[idx] = entry.value
                is CpEntry.DoubleVal -> resolvedLdcs[idx] = entry.value
                is CpEntry.StringRef -> {
                    val utf = (constantPool.getOrNull(entry.stringIndex) as? CpEntry.Utf8)?.value ?: ""
                    resolvedLdcs[idx] = utf.intern()
                }
                is CpEntry.MemberRef -> {
                    val cRef = constantPool.getOrNull(entry.classIndex) as? CpEntry.ClassRef
                    val owner = cRef?.let { (constantPool.getOrNull(it.nameIndex) as? CpEntry.Utf8)?.value }
                    val nt = constantPool.getOrNull(entry.nameAndTypeIndex) as? CpEntry.NameAndType
                    val mName = nt?.let { (constantPool.getOrNull(it.nameIndex) as? CpEntry.Utf8)?.value }
                    val mDesc = nt?.let { (constantPool.getOrNull(it.descriptorIndex) as? CpEntry.Utf8)?.value }
                    if (owner != null && mName != null && mDesc != null) {
                        val isMethod = mDesc.startsWith('(')
                        val pTypes = if (isMethod) parseMethodParamTypes(mDesc) else emptyList()
                        resolvedMembers[idx] = ResolvedMember(
                            owner = owner,
                            name = mName,
                            descriptor = mDesc,
                            fieldKey = "$mName:$mDesc",
                            paramTypes = pTypes,
                            argCount = pTypes.size,
                            isVoidReturn = isMethod && mDesc.endsWith(")V")
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    fun findMethod(name: String, descriptor: String? = null): ParsedMethod? {
        if (descriptor != null) {
            return methodBySig["$name$descriptor"]
        }
        return methods.firstOrNull { it.name == name }
    }

    fun hasField(name: String, descriptor: String): Boolean =
        fields.any { it.name == name && it.descriptor == descriptor }
}

sealed class CpEntry {
    data class Utf8(val value: String) : CpEntry()
    data class IntVal(val value: Int) : CpEntry()
    data class FloatVal(val value: Float) : CpEntry()
    data class LongVal(val value: Long) : CpEntry()
    data class DoubleVal(val value: Double) : CpEntry()
    data class ClassRef(val nameIndex: Int) : CpEntry()
    data class StringRef(val stringIndex: Int) : CpEntry()
    data class MemberRef(val tag: Int, val classIndex: Int, val nameAndTypeIndex: Int) : CpEntry()
    data class NameAndType(val nameIndex: Int, val descriptorIndex: Int) : CpEntry()
    data class Placeholder(val tag: Int) : CpEntry()
}

data class ParsedField(
    val accessFlags: Int,
    val name: String,
    val descriptor: String,
    val constantValue: Any? = null
)

data class ExceptionHandler(
    val startPc: Int,
    val endPc: Int,
    val handlerPc: Int,
    val catchType: String? // null means catch-all (finally)
)

data class ParsedMethod(
    val accessFlags: Int,
    val name: String,
    val descriptor: String,
    val maxStack: Int,
    val maxLocals: Int,
    val code: ByteArray?,
    val exceptionHandlers: List<ExceptionHandler> = emptyList()
) {
    val paramTypes: List<Char> = parseMethodParamTypes(descriptor)
    val isVoidReturn: Boolean = descriptor.endsWith(")V")
}

internal fun parseMethodParamTypes(desc: String): List<Char> {
    if (!desc.startsWith('(')) return emptyList()
    val result = ArrayList<Char>(4)
    var i = 1
    val len = desc.length
    while (i < len && desc[i] != ')') {
        when (val c = desc[i]) {
            'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z' -> {
                result.add(c)
                i++
            }
            'L' -> {
                result.add('L')
                val semi = desc.indexOf(';', i)
                i = if (semi >= 0) semi + 1 else len
            }
            '[' -> {
                result.add('[')
                while (i < len && desc[i] == '[') i++
                if (i < len && desc[i] == 'L') {
                    val semi = desc.indexOf(';', i)
                    i = if (semi >= 0) semi + 1 else len
                } else {
                    i++
                }
            }
            else -> i++
        }
    }
    return result
}

object ClassFileParser {

    fun parse(bytes: ByteArray): ParsedClassFile? {
        return runCatching {
            val dis = DataInputStream(ByteArrayInputStream(bytes))
            val magic = dis.readInt()
            if (magic != 0xCAFEBABE.toInt()) return null
            dis.readUnsignedShort() // minor
            dis.readUnsignedShort() // major

            val cpCount = dis.readUnsignedShort()
            val cp = arrayOfNulls<CpEntry>(cpCount)
            var i = 1
            while (i < cpCount) {
                val tag = dis.readUnsignedByte()
                when (tag) {
                    1 -> cp[i] = CpEntry.Utf8(dis.readUTF())
                    3 -> cp[i] = CpEntry.IntVal(dis.readInt())
                    4 -> cp[i] = CpEntry.FloatVal(dis.readFloat())
                    5 -> {
                        cp[i] = CpEntry.LongVal(dis.readLong())
                        i++
                    }
                    6 -> {
                        cp[i] = CpEntry.DoubleVal(dis.readDouble())
                        i++
                    }
                    7 -> cp[i] = CpEntry.ClassRef(dis.readUnsignedShort())
                    8 -> cp[i] = CpEntry.StringRef(dis.readUnsignedShort())
                    9, 10, 11 -> cp[i] = CpEntry.MemberRef(tag, dis.readUnsignedShort(), dis.readUnsignedShort())
                    12 -> cp[i] = CpEntry.NameAndType(dis.readUnsignedShort(), dis.readUnsignedShort())
                    15 -> {
                        dis.readUnsignedByte(); dis.readUnsignedShort()
                        cp[i] = CpEntry.Placeholder(tag)
                    }
                    16 -> {
                        dis.readUnsignedShort()
                        cp[i] = CpEntry.Placeholder(tag)
                    }
                    18 -> {
                        dis.readUnsignedShort(); dis.readUnsignedShort()
                        cp[i] = CpEntry.Placeholder(tag)
                    }
                    else -> return null
                }
                i++
            }

            fun utf8(idx: Int): String = (cp.getOrNull(idx) as? CpEntry.Utf8)?.value ?: ""
            fun className(idx: Int): String? {
                val ref = cp.getOrNull(idx) as? CpEntry.ClassRef ?: return null
                return utf8(ref.nameIndex)
            }
            fun constantVal(idx: Int): Any? = when (val entry = cp.getOrNull(idx)) {
                is CpEntry.IntVal -> entry.value
                is CpEntry.FloatVal -> entry.value
                is CpEntry.LongVal -> entry.value
                is CpEntry.DoubleVal -> entry.value
                is CpEntry.StringRef -> utf8(entry.stringIndex).intern()
                else -> null
            }

            dis.readUnsignedShort() // access_flags
            val thisClass = className(dis.readUnsignedShort()) ?: "UnknownClass"
            val superClass = className(dis.readUnsignedShort())

            val interfacesCount = dis.readUnsignedShort()
            val interfaces = ArrayList<String>(interfacesCount)
            repeat(interfacesCount) {
                className(dis.readUnsignedShort())?.let { interfaces.add(it) }
            }

            val fieldsCount = dis.readUnsignedShort()
            val fields = ArrayList<ParsedField>(fieldsCount)
            repeat(fieldsCount) {
                val flags = dis.readUnsignedShort()
                val name = utf8(dis.readUnsignedShort())
                val desc = utf8(dis.readUnsignedShort())
                val attrCount = dis.readUnsignedShort()
                var constVal: Any? = null
                repeat(attrCount) {
                    val attrName = utf8(dis.readUnsignedShort())
                    val len = dis.readInt()
                    if (attrName == "ConstantValue" && len == 2) {
                        constVal = constantVal(dis.readUnsignedShort())
                    } else {
                        dis.skipBytes(len)
                    }
                }
                fields.add(ParsedField(flags, name, desc, constVal))
            }

            val methodsCount = dis.readUnsignedShort()
            val methods = ArrayList<ParsedMethod>(methodsCount)
            repeat(methodsCount) {
                val flags = dis.readUnsignedShort()
                val name = utf8(dis.readUnsignedShort())
                val desc = utf8(dis.readUnsignedShort())
                val attrCount = dis.readUnsignedShort()
                var maxStack = 16
                var maxLocals = 16
                var bytecode: ByteArray? = null
                val handlers = ArrayList<ExceptionHandler>()

                repeat(attrCount) {
                    val attrName = utf8(dis.readUnsignedShort())
                    val attrLen = dis.readInt()
                    if (attrName == "Code" && attrLen >= 12) {
                        maxStack = dis.readUnsignedShort()
                        maxLocals = dis.readUnsignedShort()
                        val codeLen = dis.readInt()
                        val buf = ByteArray(codeLen)
                        dis.readFully(buf)
                        bytecode = buf

                        val exTableLen = dis.readUnsignedShort()
                        repeat(exTableLen) {
                            val startPc = dis.readUnsignedShort()
                            val endPc = dis.readUnsignedShort()
                            val handlerPc = dis.readUnsignedShort()
                            val catchTypeIdx = dis.readUnsignedShort()
                            val catchName = if (catchTypeIdx == 0) null else className(catchTypeIdx)
                            handlers.add(ExceptionHandler(startPc, endPc, handlerPc, catchName))
                        }

                        val subAttrCount = dis.readUnsignedShort()
                        repeat(subAttrCount) {
                            dis.readUnsignedShort()
                            val subLen = dis.readInt()
                            dis.skipBytes(subLen)
                        }
                    } else {
                        dis.skipBytes(attrLen)
                    }
                }
                methods.add(ParsedMethod(flags, name, desc, maxStack, maxLocals, bytecode, handlers))
            }

            ParsedClassFile(thisClass, superClass, interfaces, cp, fields, methods)
        }.getOrNull()
    }
}
