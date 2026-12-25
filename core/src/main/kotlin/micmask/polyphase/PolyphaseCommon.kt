// SPDX-License-Identifier: GPL-3.0-only
// Protobuf/Tensor/Node and rewrite math derived from MicMask RvcPolyphase,
// source e408f5f17d75bd4ce5413685c78936cb6fe19671, GPL v3 LICENSE.
// Normative guards/math: Algorithm polyphase.py at 25c19f92.
package micmask.polyphase

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pure graph reference. Official GraphValidator and explicit limited contracts are distinct.
 * Structural plans never activate: consumers must independently qualify actual runtime
 * numerics, complete outputs, production benefit and resource ownership before selection.
 * Limited validation is not an Android implementation of the official ONNX checker. */
object PolyphaseCommon {
    const val VERSION = "ort-poly-auto-v1"
    const val LIMITED_VERSION = "ort-poly-limited-v1"
    const val LIMITED_V2_VERSION = "ort-poly-limited-v2-unused-imports"
    const val GEOMETRY40K_VERSION = "ort-poly-limited-v2-40k-geometry-declarations-v1"
    private data class FamilySelection(val width:Long,val frames:Int,val native:Boolean)
    /** Explicit metadata-absent 40k route, at the same declared-shape assurance level
     * as the metadata route. No source provenance callback or metadata synthesis. */
    fun plan40kGeometryLimitedV2(source:ByteArray):Map<String,Any?> =
        limitedPlanOwned(source.copyOf(),true,geometryOnly=true)
    fun prepare40kGeometryRandomDiagnosticLimitedV2(source:ByteArray):RandomDiagnostic =
        prepareRandomDiagnosticOwned(source,true,geometryOnly=true)
    fun interface GraphValidator { fun validate(model: ByteArray) }
    class InvalidGraph(message: String, cause: Throwable? = null) : Exception(message, cause)
    class ValidatorUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)
    class ConversionException(val plan: Map<String, Any?>, cause: Throwable? = null) : Exception(plan["code"].toString(), cause)
    data class Candidate(val bytes: ByteArray, val plan: Map<String, Any?>)
    private class Guard(val label: String) : IllegalArgumentException(label)
    private fun expect(ok: Boolean, label: String) { if (!ok) throw Guard(label) }
    private class F(val tag: Int, val wire: Int, val a: ByteArray, val start: Int, val pos: Int, val end: Int, val n: Long) {
        fun bytes() = a.copyOfRange(pos, end)
        fun text() = bytes().toString(Charsets.UTF_8)
        fun message() = parse(a, pos, end)
        fun raw() = a.copyOfRange(start, end)
    }
    private fun parse(a: ByteArray, from: Int = 0, stop: Int = a.size): List<F> {
        val out = ArrayList<F>()
        var p = from
        fun varint(): Long {
            var v = 0L
            for (shift in 0..63 step 7) {
                require(p < stop) { "truncated protobuf" }
                val b = a[p++].toInt() and 255
                require(shift != 63 || b <= 1)
                v = v or ((b and 127).toLong() shl shift)
                if (b < 128) return v
            }
            error("invalid varint")
        }
        while (p < stop) {
            val start = p
            val key = varint()
            require(key ushr 3 in 1..536870911L)
            val tag = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            require(tag > 0 && tag <= 536870911)
            var n = 0L
            val pos: Int
            when (wire) {
                0 -> { pos = p; n = varint() }
                1 -> { pos = p; p += 8 }
                2 -> { val len = varint(); require(len in 0..(stop-p).toLong()); pos = p; p += len.toInt() }
                5 -> { pos = p; p += 4 }
                else -> error("unsupported protobuf field")
            }
            require(p <= stop)
            out.add(F(tag,wire,a,start,pos,p,n))
            require(out.size <= 200000)
        }
        return out
    }
    private fun List<F>.one(k: Int) = single { it.tag == k }
    private fun List<F>.str(k: Int) = singleOrNull { it.tag == k }?.text().orEmpty()
    private fun List<F>.num(k: Int, default: Long = 0) = singleOrNull { it.tag == k }?.n ?: default
    private fun vi(v: Long): ByteArray {
        val b = ByteArrayOutputStream()
        var x = v
        while (x ushr 7 != 0L) { b.write((x.toInt() and 127) or 128); x = x ushr 7 }
        b.write(x.toInt())
        return b.toByteArray()
    }
    private fun join(parts: Iterable<ByteArray>) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
    private fun fld(k: Int, data: ByteArray) = join(listOf(vi((k*8+2).toLong()),vi(data.size.toLong()),data))
    private fun num(k: Int, v: Long) = vi((k*8).toLong()) + vi(v)
    private fun str(k: Int, s: String) = fld(k,s.toByteArray())
    private fun ints(f: List<F>, k: Int): LongArray {
        val values = ArrayList<Long>()
        for (x in f.filter { it.tag==k }) {
            if (x.wire==0) values.add(x.n)
            else {
                require(x.wire==2)
                var i=x.pos
                while(i<x.end) {
                    var v=0L; var shift=0
                    do {
                        require(i<x.end && shift<=63)
                        val c=x.a[i++].toInt() and 255
                        v=v or ((c and 127).toLong() shl shift);shift+=7
                    } while(c>=128)
                    values.add(v)
                }
            }
        }
        return values.toLongArray()
    }
    private class Tensor(val f: List<F>) {
        val name=f.str(8)
        val dims=ints(f,1)
                val type=f.num(2).toInt()
        // External data is classified by plan(), before any tensor is read.
        fun floatData(): FloatArray {
            require(type==1)
            val n=dims.fold(1L){a,b -> require(b>0 && a<=10000000/b);a*b}.toInt()
            val raw=f.singleOrNull { it.tag==9 }
            val b=if(raw!=null) raw.bytes() else join(f.filter{it.tag==4}.map {
                require(it.wire==2 || it.wire==5);it.bytes()
            })
            require(b.size==n*4)
            val bb=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(n) { bb.float }
        }
        fun longs(): LongArray {
            require(type==7)
            val raw=f.singleOrNull{it.tag==9} ?: return ints(f,7)
            require((raw.end-raw.pos)%8==0)
            val b=ByteBuffer.wrap(raw.bytes()).order(ByteOrder.LITTLE_ENDIAN)
            return LongArray(b.remaining()/8){b.long}
        }
    }
    private class Node(val f: List<F>) {
        val name=f.str(3); val op=f.str(4)
        val input=f.filter{it.tag==1}.map{it.text()}
        val output=f.filter{it.tag==2}.map{it.text()}
        val attrs=f.filter{it.tag==5}.map{it.message()}.associateBy{it.str(1)}
        // Do not classify duplicate attrs before the normative checker stage.
        // Official validator must reject them before any role/math use.
        fun numbers(k:String, default:LongArray) = attrs[k]?.let {
            if(it.num(20)==2L) longArrayOf(it.num(3)) else { require(it.num(20)==7L);ints(it,8) }
        } ?: default
        fun attr(k:String, expected:LongArray) = require(numbers(k,expected).contentEquals(expected)) { "attribute $name $k" }
        fun basic(inputs:Int) { require(op=="ConvTranspose" && input.size==inputs && output.size==1 && f.str(7).isEmpty()) }
    }

    private fun shape(v: List<F>): Pair<Long, List<Long?>> {
        val t = v.filter { it.tag==2 }.flatMap { it.message() }.filter { it.tag==1 }.flatMap { it.message() }
        return (t.lastOrNull { it.tag==1 }?.n ?: 0L) to t.filter { it.tag==2 }.flatMap { it.message() }.filter { it.tag == 1 }.map {
            val last=it.message().lastOrNull { d -> d.tag==1 || d.tag==2 }
            last?.takeIf { d -> d.tag==1 }?.n
        }
    }
    private class Graph(val root: List<F>) {
        // ONNX ModelProto singular message occurrences merge in wire order.
        val fields = root.filter { it.tag == 7 }.flatMap { it.message() }
        val nodes = fields.filter { it.tag == 1 }.map { Node(it.message()) }
        val tensors = fields.filter { it.tag == 5 }.map { Tensor(it.message()) }
        val init = tensors.associateBy { it.name }
        val producer = nodes.indices.flatMap { i -> nodes[i].output.filter { it.isNotEmpty() }.map { it to i } }.toMap()
        val inputs = fields.filter { it.tag == 11 }.map { it.message() }
        val outputs = fields.filter { it.tag == 12 }.map { it.message() }
        fun node(key: String) = producer[key]?.let { nodes[it] }
        fun users(key: String) = nodes.filter { key in it.input }
        fun literal(key: String, visiting: Set<String> = emptySet()): Tensor {
            check(key !in visiting) { "cyclic constant expression" }
            init[key]?.let { return it }
            val n = node(key) ?: throw Guard("missing constant")
            if (n.op == "Constant") {
                val a = n.f.filter { it.tag == 5 && it.message().str(1) == "value" }
                expect(a.size == 1, "constant attribute")
                return Tensor(a.single().message().one(5).message())
            }
            if (n.op == "Unsqueeze" && n.input.size == 2 &&
                literal(n.input[1], visiting + key).longs().contentEquals(longArrayOf(0))) {
                val t = literal(n.input[0], visiting + key)
                return Tensor(parse(join(listOf(num(1, 1)) + t.dims.map { num(1, it) } +
                    t.f.filter { it.tag != 1 }.map { it.raw() })))
            }
            // Same unexpected-implementation boundary as Python, not ordinary mismatch.
            throw IllegalArgumentException("unsupported constant expression")
        }
        fun constant(key: String, vararg values: Long) = literal(key).longs().contentEquals(values)
        fun constantShape(key: String, dims: List<Long>, vararg values: Long): Boolean {
            val t = literal(key)
            return t.dims.toList() == dims && t.longs().contentEquals(values)
        }
    }

    /** Small metadata reader; preserves JSON number types and duplicate object keys.
     * Python json.loads also accepts NaN/Infinity; they are never integer fields.
     * This is not a graph or shape-expression evaluator. */
    private class Metadata(private val text: String) {
        var duplicate = false
        private var p = 0
        private fun ws() { while (p < text.length && text[p] in " \t\r\n") p++ }
        private fun take(c: Char) { ws(); require(p < text.length && text[p++] == c) }
        private fun string(): String {
            take('"'); val out = StringBuilder()
            while (p < text.length) {
                val c = text[p++]
                if (c == '"') return out.toString()
                require(c >= ' ')
                if (c != '\\') out.append(c) else {
                    require(p < text.length)
                    when (val e = text[p++]) {
                        '"', '\\', '/' -> out.append(e)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> { require(p + 4 <= text.length); val hex=text.substring(p,p+4); require(hex.all { it in "0123456789abcdefABCDEF" }); out.append(hex.toInt(16).toChar()); p += 4 }
                        else -> error("invalid escape")
                    }
                }
            }
            error("unterminated string")
        }
        private fun value(): Any? {
            ws(); require(p < text.length)
            when (text[p]) {
                '"' -> return string()
                '{' -> {
                    take('{'); val out = linkedMapOf<String, Any?>(); ws()
                    if (p < text.length && text[p] == '}') { p++; return out }
                    while (true) {
                        val k = string(); take(':'); val v = value()
                        if (out.containsKey(k)) duplicate = true
                        out[k] = v; ws(); require(p < text.length)
                        if (text[p] == '}') { p++; return out }
                        take(',')
                    }
                }
                '[' -> {
                    take('['); val out = arrayListOf<Any?>(); ws()
                    if (p < text.length && text[p] == ']') { p++; return out }
                    while (true) {
                        out.add(value()); ws(); require(p < text.length)
                        if (text[p] == ']') { p++; return out }
                        take(',')
                    }
                }
            }
            for ((word, v) in listOf("true" to true, "false" to false, "null" to null,
                "NaN" to Double.NaN, "Infinity" to Double.POSITIVE_INFINITY, "-Infinity" to Double.NEGATIVE_INFINITY)) {
                if (text.startsWith(word, p)) { p += word.length; return v }
            }
            val start = p
            while (p < text.length && text[p] !in ",]} \t\r\n") p++
            val s = text.substring(start, p)
            require(Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?").matches(s))
            return if (s.any { it in ".eE" }) s.toDouble() else java.math.BigInteger(s)
        }
        fun read(): Any? { val v = value(); ws(); require(p == text.length); return v }
    }

    private fun basePlan(): LinkedHashMap<String, Any?> = linkedMapOf(
        "structure_version" to VERSION, "status" to "unknown", "stage" to "metadata", "code" to "MISSING_METADATA",
        "family" to null, "frames" to null, "activation_allowed" to false,
        "runtime_required" to listOf("same_random_array_numerics", "actual_shape", "full_finite", "same_configuration_benefit"),
        "runtime_qualification" to "not_assessed", "performance_qualification" to "not_assessed")
    private fun validate(bytes: ByteArray, validator: GraphValidator?) {
        if (validator == null) throw ValidatorUnavailable("GraphValidator required; Android adapter missing")
        // An adapter cannot mutate the bytes subsequently parsed or returned by core.
        validator.validate(bytes.copyOf())
    }

    fun plan(source: ByteArray, validator: GraphValidator?): Map<String, Any?> = planOwned(source.copyOf(), validator)
    private class LimitedFailure(val status: String, val code: String) : Exception(code)
    private fun limitedExpect(ok: Boolean, code: String) { if (!ok) throw LimitedFailure("limited_invalid",code) }
    private fun limitedUnsupported(ok: Boolean, code: String) { if (!ok) throw LimitedFailure("limited_unsupported",code) }
    private fun limitedFields(plan: Map<String,Any?>, v2:Boolean=false): LinkedHashMap<String,Any?> = LinkedHashMap(plan).also {
        val version=if(v2)LIMITED_V2_VERSION else LIMITED_VERSION
        it["structure_version"]=version; it["validation_kind"]="limited_structure"
        it["validation_version"]=version; it["official_checker_executed"]=false; it["official_checker_pass"]=null
        it["activation_allowed"]=false; it["deployment_qualification"]="not_deployable"
        it["runtime_adapter_qualification"]="not_assessed"
        if(it["status"]=="structural_pass_pending_runtime") {
            it["status"]="limited_pass_pending_runtime";it["code"]="LIMITED_STRUCTURE_ONLY"
        }
    }
    /** Explicit B contract. No GraphValidator parameter and no official-checker claim. */
    fun planLimited(source: ByteArray): Map<String,Any?> = limitedPlanOwned(source.copyOf())
    fun planLimitedV2(source: ByteArray): Map<String,Any?> = limitedPlanOwned(source.copyOf(),true)
    private fun limitedPlanOwned(owned: ByteArray,v2:Boolean=false,geometryOnly:Boolean=false): Map<String,Any?> {
        try { LimitedCheck(owned,v2).run() } catch(e: LimitedFailure) {
            return limitedFields(basePlan(),v2).also { it["status"]=e.status;it["stage"]="limited_validation";it["code"]=e.code }
        }
        return limitedFields(planOwned(owned,null,true,geometryOnly),v2).also {
            it["shape_evidence"]="declarations_pending_runtime"
            if(geometryOnly) {
                it["validation_version"]=GEOMETRY40K_VERSION;it["structure_version"]=GEOMETRY40K_VERSION
                it["source_contract_kind"]="graph_geometry_declarations";it["metadata_injected"]=false
                it["rate_evidence"]="family_sample_ratio_convention_not_clock_proof"
            }

        }
    }
    fun rewriteLimited(source: ByteArray): Candidate = rewriteLimitedOwned(source,false)
    fun rewriteLimitedV2(source: ByteArray): Candidate = rewriteLimitedOwned(source,true)
    private fun rewriteLimitedOwned(source:ByteArray,v2:Boolean,geometryOnly:Boolean=false):Candidate {
        val owned=source.copyOf(); val p=limitedPlanOwned(owned,v2,geometryOnly)
        if(p["status"]!="limited_pass_pending_runtime") throw ConversionException(p)
        try {
            val g=Graph(parse(owned));val native=p["family"]=="native48";val frames=p["frames"] as Int
            val indices=contract(g,frames,native,owned,null,false)
            val candidate=rewriteGraph(g,frames,native,indices)
            LimitedCheck(candidate,v2).run() // exact produced bytes, not a source verdict
            // Rewritten graphs cannot re-enter family matching; generated spec below checks replacements.
            return Candidate(candidate,p)
        } catch(e: Exception) {
            val failed=LinkedHashMap(p);failed["status"]="limited_rewrite_failed";failed["stage"]="limited_candidate"
            failed["code"]=if(e is LimitedFailure)e.code else "LIMITED_REWRITE_EXCEPTION"
            throw ConversionException(failed,e)
        }
    }

    /** Bounded wire/SSA/storage validation, deliberately not an ONNX schema/type engine. */
    private class LimitedCheck(private val bytes: ByteArray,private val unusedImportsV2:Boolean=false) {
        private var fieldCount=0
        private var scanBytes=0L
        private var itemCount=0
        private fun alive() { if(Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("limited validation cancelled") }
        private fun read(a: ByteArray, from: Int=0, stop: Int=a.size): List<F> {
            alive();scanBytes += stop-from
            limitedExpect(scanBytes<=bytes.size.toLong()*8+1048576,"LIMITED_SCAN_BYTE_BUDGET")
            val fields=try { parse(a,from,stop) } catch(e: IllegalArgumentException) {
                throw LimitedFailure("limited_invalid","MALFORMED_PROTOBUF")
            } catch(e: IllegalStateException) { throw LimitedFailure("limited_invalid","MALFORMED_PROTOBUF") }
            fieldCount+=fields.size;limitedExpect(fieldCount<=500000,"LIMITED_FIELD_BUDGET")
            return fields
        }
        private fun msg(f: F): List<F> { limitedExpect(f.wire==2,"PROTO_WIRE_TYPE");return read(f.a,f.pos,f.end) }
        private fun singular(f: List<F>, tags: Set<Int>) {
            limitedExpect(tags.all { k -> f.count { it.tag==k }<=1 },"DUPLICATE_SINGULAR_FIELD")
        }
        private fun wire(f: List<F>, tags: Set<Int>, expected: Int) {
            limitedExpect(f.filter { it.tag in tags }.all { it.wire==expected },"PROTO_WIRE_TYPE")
        }
        private fun text(f: F): String {
            limitedExpect(f.wire==2,"PROTO_WIRE_TYPE")
            return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(f.a,f.pos,f.end-f.pos)).toString() }
                catch(e: java.nio.charset.CharacterCodingException) { throw LimitedFailure("limited_invalid","INVALID_UTF8") }
        }
        private fun packed(f: List<F>, tag: Int): List<Long> {
            val result=arrayListOf<Long>()
            for(x in f.filter { it.tag==tag }) {
                if(x.wire==0) result.add(x.n) else {
                    limitedExpect(x.wire==2,"PROTO_WIRE_TYPE");var p=x.pos
                    while(p<x.end) {
                        var v=0L;var ended=false
                        for(shift in 0..63 step 7) {
                            limitedExpect(p<x.end,"TRUNCATED_PACKED_VARINT")
                            val b=x.a[p++].toInt() and 255
                            limitedExpect(shift!=63 || b<=1,"OVERFLOW_PACKED_VARINT")
                            v=v or ((b and 127).toLong() shl shift)
                            if(b<128) { ended=true;break }
                        }
                        limitedExpect(ended,"OVERFLOW_PACKED_VARINT");result.add(v)
                        limitedExpect(result.size<=10000000,"LIMITED_TENSOR_ELEMENT_BUDGET")
                    }
                }
            }
            return result
        }
        private fun tensor(f: List<F>, named: Boolean) {
            alive();itemCount++;limitedExpect(itemCount<=20000,"LIMITED_TENSOR_BUDGET")
            limitedUnsupported(f.none { it.tag in setOf(3,13,14,16) },"UNSUPPORTED_TENSOR_CONSTRUCT")
            limitedUnsupported(f.all { it.tag in setOf(1,2,4,5,6,7,8,9,10,11,12) },"UNSUPPORTED_TENSOR_FIELD")
            singular(f,setOf(2,8,9,12));wire(f,setOf(2),0);wire(f,setOf(8,9,12),2)
            f.filter { it.tag in setOf(8,12) }.forEach { text(it) }
            if(named) limitedExpect(f.str(8).isNotEmpty(),"EMPTY_INITIALIZER_NAME")
            val dims=packed(f,1);limitedUnsupported(dims.size<=16,"UNSUPPORTED_TENSOR_RANK")
            var count=1L
            for(d in dims) { limitedExpect(d>=0,"NEGATIVE_TENSOR_DIMENSION");limitedExpect(d==0L || count<=64000000L/d,"LIMITED_TENSOR_ELEMENT_BUDGET");count*=d }
            val type=f.num(2).toInt()
            val width=mapOf(1 to 4,2 to 1,3 to 1,6 to 4,7 to 8,9 to 1)[type]
            limitedUnsupported(width!=null,"UNSUPPORTED_TENSOR_DTYPE")
            val raw=f.singleOrNull { it.tag==9 }
            val data=f.filter { it.tag in setOf(4,5,6,7,9,10,11) }
            if(raw!=null) {
                limitedExpect(data.size==1,"MIXED_TENSOR_STORAGE")
                limitedExpect((raw.end-raw.pos).toLong()==count*width!!,"TENSOR_STORAGE_LENGTH")
                if(type==9) limitedExpect((raw.pos until raw.end).all { raw.a[it].toInt() in 0..1 },"BOOL_TENSOR_VALUE")
            } else {
                val tag=if(type==1)4 else if(type==7)7 else 5
                limitedExpect(data.all { it.tag==tag },"TENSOR_STORAGE_KIND")
                if(type==1) {
                    var n=0L
                    for(x in data) { limitedExpect(x.wire==2 || x.wire==5,"PROTO_WIRE_TYPE");limitedExpect((x.end-x.pos)%4==0,"TENSOR_STORAGE_LENGTH");n+=(x.end-x.pos)/4 }
                    limitedExpect(n==count,"TENSOR_STORAGE_LENGTH")
                } else {
                    val values=packed(f,tag);limitedExpect(values.size.toLong()==count,"TENSOR_STORAGE_LENGTH")
                    val range=when(type) { 2->0L..255L;3->-128L..127L;6->Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong();9->0L..1L;else->Long.MIN_VALUE..Long.MAX_VALUE }
                    limitedExpect(values.all { it in range },"TENSOR_STORAGE_VALUE_RANGE")
                }
            }
        }
        private fun valueInfo(f: List<F>) {
            singular(f,setOf(1,2,3));wire(f,setOf(1,2,3),2)
            limitedUnsupported(f.all { it.tag in setOf(1,2,3) },"UNSUPPORTED_VALUE_INFO_FIELD")
            f.filter { it.tag in setOf(1,3) }.forEach { text(it) }
            val tf=f.singleOrNull { it.tag==2 };limitedExpect(tf!=null,"MISSING_VALUE_TYPE")
            val type=msg(tf!!);limitedUnsupported(type.size==1 && type[0].tag==1,"UNSUPPORTED_VALUE_TYPE")
            val tensor=msg(type[0]);singular(tensor,setOf(1,2));wire(tensor,setOf(1),0);wire(tensor,setOf(2),2)
            limitedUnsupported(tensor.all { it.tag in setOf(1,2) },"UNSUPPORTED_TENSOR_TYPE_FIELD")
            limitedUnsupported(tensor.num(1) in setOf(1L,2L,3L,6L,7L,9L),"UNSUPPORTED_VALUE_DTYPE")
            val sf=tensor.singleOrNull { it.tag==2 };limitedExpect(sf!=null,"MISSING_VALUE_SHAPE")
            val shape=msg(sf!!);limitedUnsupported(shape.size<=16,"UNSUPPORTED_VALUE_RANK")
            for(d in shape) {
                limitedExpect(d.tag==1,"INVALID_SHAPE_FIELD")
                val dim=msg(d);singular(dim,setOf(1,2,3));wire(dim,setOf(1),0);wire(dim,setOf(2,3),2)
                limitedUnsupported(dim.all { it.tag in setOf(1,2,3) },"UNSUPPORTED_DIMENSION_FIELD")
                limitedExpect(dim.count { it.tag in setOf(1,2) }<=1,"AMBIGUOUS_DIMENSION")
                limitedExpect(dim.none { it.tag==1 && it.n<0 },"NEGATIVE_VALUE_DIMENSION")
                dim.filter { it.tag in setOf(2,3) }.forEach { text(it) }
            }
        }
        private fun attributes(n: List<F>) {
            val seen=hashSetOf<String>()
            for(af in n.filter { it.tag==5 }) {
                val a=msg(af);singular(a,setOf(1,2,3,4,5,6,13,20,21,22));wire(a,setOf(1,4,5,13,21),2);wire(a,setOf(3,20),0);wire(a,setOf(2),5)
                val name=a.str(1);limitedExpect(name.isNotEmpty() && seen.add(name),"DUPLICATE_OR_EMPTY_ATTRIBUTE")
                a.filter { it.tag in setOf(1,13,21) }.forEach { text(it) }
                limitedUnsupported(a.none { it.tag in setOf(6,11,14,15,22,23) },"UNSUPPORTED_GRAPH_OR_TYPED_ATTRIBUTE")
                limitedUnsupported(a.none { it.tag==21 },"UNSUPPORTED_ATTRIBUTE_REFERENCE")
                limitedUnsupported(a.all { it.tag in setOf(1,2,3,4,5,7,8,9,10,13,20) },"UNSUPPORTED_ATTRIBUTE_FIELD")
                val kind=a.num(20).toInt()
                val payload=mapOf(1 to 2,2 to 3,3 to 4,4 to 5,6 to 7,7 to 8,8 to 9,9 to 10)[kind]
                limitedUnsupported(payload!=null,"UNSUPPORTED_ATTRIBUTE_TYPE")
                limitedExpect(a.filter { it.tag in 2..12 }.all { it.tag==payload },"ATTRIBUTE_PAYLOAD_TYPE_CONFLICT")
                if(kind in 1..4) limitedExpect(a.count { it.tag==payload }==1,"MISSING_ATTRIBUTE_PAYLOAD")
                when(kind) {
                    4,9 -> a.filter { it.tag==payload }.forEach { tensor(msg(it),false) }
                    6 -> a.filter { it.tag==7 }.forEach { limitedExpect(it.wire==2 || it.wire==5,"PROTO_WIRE_TYPE");limitedExpect((it.end-it.pos)%4==0,"ATTRIBUTE_STORAGE_LENGTH") }
                    7 -> packed(a,8)
                    8 -> wire(a,setOf(9),2)
                }
            }
        }
        fun run() {
            alive();limitedExpect(bytes.isNotEmpty(),"EMPTY_PROTOBUF")
            limitedExpect(bytes.size<=192*1024*1024,"LIMITED_MODEL_BYTE_BUDGET")
            val root=read(bytes)
            singular(root,setOf(1,2,3,4,5,6));wire(root,setOf(1,5),0);wire(root,setOf(2,3,4,6,7,8,14),2)
            limitedUnsupported(root.none { it.tag in setOf(20,25) },"UNSUPPORTED_TRAINING_OR_FUNCTIONS")
            limitedUnsupported(root.all { it.tag in setOf(1,2,3,4,5,6,7,8,14) },"UNSUPPORTED_MODEL_FIELD")
            limitedExpect(root.count { it.tag==1 }==1,"MISSING_IR_VERSION")
            limitedUnsupported(root.num(1)==8L,"UNSUPPORTED_IR_VERSION")
            root.filter { it.tag in setOf(2,3,4,6) }.forEach { text(it) }
            val imports=root.filter { it.tag==8 }.map { msg(it) }
            val domains=hashSetOf<String>()
            for(o in imports) {
                singular(o,setOf(1,2));wire(o,setOf(1),2);wire(o,setOf(2),0)
                limitedUnsupported(o.all { it.tag in setOf(1,2) },"UNSUPPORTED_OPSET_FIELD")
                limitedExpect(domains.add(o.str(1)),"DUPLICATE_OPSET_DOMAIN")
            }
            if(unusedImportsV2) {
                limitedUnsupported(imports.size in 1..16,"LIMITED_OPSET_IMPORT_BUDGET")
                limitedUnsupported(imports.count { it.str(1).isEmpty() }==1,"UNSUPPORTED_STANDARD_OPSET_IDENTITY")
                for(o in imports) {
                    val d=o.str(1)
                    o.filter { it.tag==1 }.forEach { text(it) }
                    limitedUnsupported(d.isEmpty() || (d.length<=128 && d!="ai.onnx" &&
                        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(d)),"UNSUPPORTED_EXTRA_OPSET_DOMAIN")
                    limitedExpect(o.count { it.tag==2 }==1,"MISSING_OPSET_VERSION")
                    limitedUnsupported(o.num(2)>0 && (d.isNotEmpty() || o.num(2)==17L),"UNSUPPORTED_OPSET_VERSION")
                }
                // Every node is checked standard-domain below; functions/training/subgraphs
                // remain rejected, so extra imports cannot acquire executable references.
            } else {
                limitedUnsupported(imports.size==1 && imports[0].str(1).isEmpty(),"UNSUPPORTED_OPSET_DOMAIN")
                limitedExpect(imports[0].count { it.tag==2 }==1,"MISSING_OPSET_VERSION")
                limitedUnsupported(imports[0].num(2)==17L,"UNSUPPORTED_OPSET_VERSION")
            }
            val metadataKeys=hashSetOf<String>()
            for(m in root.filter { it.tag==14 }) {
                val f=msg(m);singular(f,setOf(1,2));wire(f,setOf(1,2),2)
                limitedExpect(f.all { it.tag in setOf(1,2) } && f.count { it.tag==1 }==1 && f.count { it.tag==2 }==1,"INVALID_METADATA_ENTRY")
                f.forEach { text(it) };limitedExpect(metadataKeys.add(f.str(1)),"DUPLICATE_METADATA_KEY")
                val json=f.str(2)
                limitedExpect(json.length<=65536,"LIMITED_METADATA_BYTE_BUDGET")
                // Bound nesting before the small metadata parser is entered; strings/escapes do not count.
                var depth=0;var quoted=false;var escaped=false
                for(c in json) {
                    if(quoted) { if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='"')quoted=false }
                    else if(c=='"')quoted=true else if(c=='{' || c=='[') { depth++;limitedExpect(depth<=64,"LIMITED_METADATA_DEPTH_BUDGET") }
                    else if(c=='}' || c==']')depth--
                }
            }
            val gf=root.filter { it.tag==7 };limitedExpect(gf.isNotEmpty(),"MISSING_GRAPH")
            val graph=gf.flatMap { msg(it) }
            // Singular GraphProto messages merge; duplicate graph name/doc remains outside this narrow contract.
            singular(graph,setOf(2,10));wire(graph,setOf(1,2,5,10,11,12,13),2)
            limitedUnsupported(graph.none { it.tag in setOf(14,15) },"UNSUPPORTED_SPARSE_OR_QUANT_ANNOTATION")
            limitedUnsupported(graph.all { it.tag in setOf(1,2,5,10,11,12,13) },"UNSUPPORTED_GRAPH_FIELD")
            graph.filter { it.tag in setOf(2,10) }.forEach { text(it) }
            val nodes=graph.filter { it.tag==1 }.map { msg(it) }
            limitedExpect(nodes.size in 1..20000,"LIMITED_NODE_BUDGET")
            val tensors=graph.filter { it.tag==5 }.map { msg(it) }
            limitedExpect(tensors.size<=10000,"LIMITED_INITIALIZER_BUDGET")
            tensors.forEach { tensor(it,true) }
            val input=graph.filter { it.tag==11 }.map { msg(it) };val output=graph.filter { it.tag==12 }.map { msg(it) }
            val info=graph.filter { it.tag==13 }.map { msg(it) }
            limitedExpect(input.size==3 && output.size==1,"LIMITED_EXTERNAL_IO_COUNT")
            (input+output+info).forEach { valueInfo(it) }
            fun uniqueNames(values: List<List<F>>,code: String): Set<String> {
                val names=values.map { it.str(1) };limitedExpect(names.all { it.isNotEmpty() } && names.toSet().size==names.size,code);return names.toSet()
            }
            val inputs=uniqueNames(input,"DUPLICATE_INPUT_IDENTITY");uniqueNames(output,"DUPLICATE_OUTPUT_IDENTITY");uniqueNames(info,"DUPLICATE_VALUE_INFO_IDENTITY")
            val inits=tensors.map { it.str(8) };limitedExpect(inits.toSet().size==inits.size,"DUPLICATE_INITIALIZER_IDENTITY")
            limitedUnsupported(inputs.intersect(inits.toSet()).isEmpty(),"UNSUPPORTED_OVERRIDABLE_INITIALIZER")
            val defined=(inputs+inits).toMutableSet();val allOutputs=hashSetOf<String>();val nodeNames=hashSetOf<String>()
            val ancestry=mutableMapOf<String,Set<String>>()
            for((index,n) in nodes.withIndex()) {
                alive();singular(n,setOf(3,4,6,7,8));wire(n,setOf(1,2,3,4,5,6,7,8),2)
                limitedUnsupported(n.all { it.tag in setOf(1,2,3,4,5,6,7) },"UNSUPPORTED_NODE_FIELD")
                n.filter { it.tag in setOf(1,2,3,4,6,7) }.forEach { text(it) }
                limitedUnsupported(n.str(7).isEmpty(),"UNSUPPORTED_CUSTOM_NODE_DOMAIN")
                limitedExpect(n.str(4).isNotEmpty(),"MISSING_OPERATOR_TYPE")
                val name=n.str(3);limitedExpect(name.isEmpty() || nodeNames.add(name),"DUPLICATE_NODE_IDENTITY")
                attributes(n) // BEFORE Node.attrs.associateBy or any Graph construction.
                val ins=n.filter { it.tag==1 }.map { it.text() }.filter { it.isNotEmpty() }
                limitedExpect(ins.all { it in defined },"DANGLING_OR_NONTOPOLOGICAL_INPUT")
                val outs=n.filter { it.tag==2 }.map { it.text() }.filter { it.isNotEmpty() }
                limitedExpect(outs.isNotEmpty(),"MISSING_NODE_OUTPUT")
                limitedExpect(outs.all { it !in defined && allOutputs.add(it) },"TENSOR_IDENTITY_COLLISION")
                outs.forEach { ancestry[it]=ins.toSet() };defined.addAll(outs)
                if(name.startsWith("micmask/") || outs.any { it.startsWith("micmask/") }) generated(n)
            }
            val target=output.single().str(1)
            limitedExpect(target in allOutputs,"OUTPUT_NOT_PRODUCED")
            val reached=hashSetOf<String>();val stack=arrayListOf(target)
            while(stack.isNotEmpty()) { val key=stack.removeAt(stack.lastIndex);if(reached.add(key)) stack.addAll(ancestry[key].orEmpty()) }
            limitedExpect(inputs.all { it in reached },"EXTERNAL_INPUT_NOT_OUTPUT_REACHABLE")
            limitedExpect(info.all { it.str(1) in defined },"DANGLING_VALUE_INFO")
            val actual=input.associate { it.str(1) to shape(it) }
            val width=actual["phone"]?.second?.lastOrNull()
            limitedExpect(width in listOf(256L,768L) && actual==mapOf("phone" to (1L to listOf(1L,100L,width)),"pitch" to (7L to listOf(1L,100L)),"pitchf" to (1L to listOf(1L,100L))),"LIMITED_FIXED_INPUT_INTERFACE")
            val os=shape(output.single());limitedExpect(target=="audio" && os.first==1L && os.second.size==3,"LIMITED_AUDIO_INTERFACE")
            limitedExpect(os.second[0] in listOf(null,1L) && os.second[1] in listOf(null,1L) && os.second[2] in listOf(null,16800L,26400L),"LIMITED_AUDIO_DIMENSION_CONFLICT")
        }
        private fun generated(n: List<F>) {
            val op=n.str(4);val ins=n.filter { it.tag==1 }.map { it.text() };val outs=n.filter { it.tag==2 }.map { it.text() }
            val name=n.str(3)
            val up=Regex("micmask/up[1-3]/(.+)").matchEntire(name)
            val fir=name.takeIf { it.startsWith("micmask/fir/") }?.removePrefix("micmask/fir/")
            limitedExpect(up!=null || fir!=null,"GENERATED_NODE_NAMESPACE")
            val suffix=up?.groupValues?.get(1) ?: fir!!
            val expectedOp=if(up!=null) when(suffix) {
                "columns"->"MatMul";"split"->"Split";"a4","a1","b4","b1"->"Reshape"
                "at","bt"->"Transpose";"bfull","ashift","bshift"->"Pad";"overlap","out"->"Add";else->null
            } else when {
                suffix=="pad"->"Pad";suffix=="grid" || suffix=="out"->"Reshape"
                suffix=="phases" || suffix=="samples"->"Transpose";suffix=="bank"->"Concat"
                suffix=="left" || suffix=="right" || Regex("x([0-9]|1[0-9]|2[0-3])").matches(suffix)->"Slice"
                Regex("term([0-9]|1[0-9]|2[0-3])").matches(suffix)->"Mul"
                Regex("sum([1-9]|1[0-9]|2[0-3])").matches(suffix)->"Add";else->null
            }
            limitedExpect(expectedOp!=null && op==expectedOp,"GENERATED_ROLE_OPERATOR")
            val counts=mapOf("MatMul" to 2,"Split" to 2,"Reshape" to 2,"Transpose" to 1,"Pad" to 2,"Add" to 2,"Slice" to 3,"Concat" to 2,"Mul" to 2)
            limitedExpect(op in counts && ins.size==counts[op] && outs.size==(if(op=="Split")2 else 1),"GENERATED_OPERATOR_INTERFACE")
            val a=n.filter { it.tag==5 }.map { msg(it) }
            val expected=when(op) { "Split","Concat"->setOf("axis");"Transpose"->setOf("perm");else->emptySet() }
            limitedExpect(a.map { it.str(1) }.toSet()==expected,"GENERATED_OPERATOR_ATTRIBUTES")
            if(op=="Split") limitedExpect(a.single().num(20)==2L && a.single().num(3)==1L,"GENERATED_SPLIT_AXIS")
            if(op=="Concat") limitedExpect(a.single().num(20)==2L && a.single().num(3)==0L,"GENERATED_CONCAT_AXIS")
            if(op=="Transpose") limitedExpect(a.single().num(20)==7L && packed(a.single(),8)==
                (if(up!=null)listOf(0L,1L,3L,2L) else listOf(1L,0L)),"GENERATED_TRANSPOSE_PERM")
        }
    }
    private fun planOwned(bytes: ByteArray, validator: GraphValidator?, limited: Boolean = false,
        geometryOnly:Boolean=false): Map<String, Any?> {
        require(bytes.isNotEmpty() && bytes.size <= 192 * 1024 * 1024) { "model size" }
        val g = Graph(parse(bytes)); val r = basePlan()
        fun refuse(status: String, stage: String, code: String): Map<String, Any?> =
            LinkedHashMap(r).also { it["status"] = status; it["stage"] = stage; it["code"] = code }
        val meta = g.root.filter { it.tag == 14 }.map { it.message() }.filter { it.str(1) == "micmask" }
        if(geometryOnly && meta.isNotEmpty()) return refuse("invalid","metadata","GEOMETRY_REQUIRES_ABSENT_METADATA")
        val selected=if(geometryOnly) try { select40kGeometry(g) } catch(e:Guard) {
            return refuse("unknown","geometry",e.label)
        } else null
        if (meta.isEmpty() && selected==null) return r
        val selection:FamilySelection
        if(selected!=null) selection=selected else {
        if (meta.size > 1) return refuse("ambiguous", "metadata", "MULTIPLE_METADATA_RECORDS")
        val reader = Metadata(if(meta.isEmpty()) "{}" else meta.single().str(2))
        val value = try { reader.read() } catch (e: IllegalArgumentException) {
            return refuse("invalid", "metadata", "MALFORMED_METADATA")
        } catch (e: IllegalStateException) { return refuse("invalid", "metadata", "MALFORMED_METADATA") }
        if (value !is Map<*, *>) return refuse("invalid", "metadata", "METADATA_NOT_OBJECT")
        if (reader.duplicate) return refuse("ambiguous", "metadata", "DUPLICATE_METADATA_FIELDS")
        val keys = listOf("fmt", "embChannels", "srModel", "srOut", "f0", "frames", "outFrames")
        if (!(keys + listOf("format", "version")).all { value.containsKey(it) })
            return refuse("unknown", "metadata", "INCOMPLETE_METADATA")
        if (keys.any { value[it] !is java.math.BigInteger } || listOf("format", "version").any { value[it] !is String })
            return refuse("invalid", "metadata", "METADATA_FIELD_TYPES")
        fun eq(k: String, v: Long) = value[k] == java.math.BigInteger.valueOf(v)
        if (value["format"] != "micmask-stream" || !eq("fmt", 1) || !eq("f0", 1) || !eq("frames", 100))
            return refuse("unknown", "metadata", "UNSUPPORTED_EXPORT_CONTRACT")
        if ((!eq("srModel", 40000) && !eq("srModel", 48000)) || !eq("srOut", 48000))
            return refuse("unknown", "metadata", "UNSUPPORTED_SAMPLE_RATE")
        if (!eq("outFrames", 35) && !eq("outFrames", 55)) return refuse("unknown", "metadata", "UNSUPPORTED_OUTPUT_FRAMES")
        val width = mapOf("v1" to 256L, "v2" to 768L)[value["version"]]
        if (width == null || (eq("srModel", 48000) && width != 768L)) return refuse("unknown", "metadata", "UNSUPPORTED_VERSION_RATE")
        if (!eq("embChannels", width)) return refuse("invalid", "interface", "VERSION_WIDTH_CONFLICT")
        selection=FamilySelection(width,(value["outFrames"] as java.math.BigInteger).toInt(),eq("srModel",48000))
        }
        val width=selection.width;val frames=selection.frames;val native=selection.native
        r["family"] = if (native) "native48" else "40k-fir6-5"; r["frames"] = frames
        r["input_shape"] = listOf(1, 100, width); r["output_shape"] = listOf(1, 1, frames * 480)
        if (g.outputs.size != 1) return refuse("ambiguous", "interface", "NON_UNIQUE_OUTPUT")
        val expected = mapOf("phone" to (1L to listOf(1L,100L,width)), "pitch" to (7L to listOf(1L,100L)), "pitchf" to (1L to listOf(1L,100L)))
        if (g.inputs.size != 3 || g.inputs.associate { it.str(1) to shape(it) } != expected ||
            g.outputs[0].str(1) != "audio" || shape(g.outputs[0]).first != 1L)
            return refuse("invalid", "interface", "FIXED_INTERFACE_CONFLICT")
        val dims = shape(g.outputs[0]).second
        if (dims.size != 3 || dims.zip(listOf(1L, 1L, frames * 480L)).any { (a,b) -> a != null && a != b })
            return refuse("invalid", "interface", "OUTPUT_SHAPE_CONFLICT")
        val names = g.nodes.map { it.name }.filter { it.isNotEmpty() }
        if (names.distinct().size != names.size) return refuse("ambiguous", "structure", "DUPLICATE_NODE_IDENTITY")
        val outputs = g.nodes.flatMap { it.output }.filter { it.isNotEmpty() }
        if (g.init.size != g.tensors.size || outputs.distinct().size != outputs.size)
            return refuse("ambiguous", "structure", "DUPLICATE_TENSOR_IDENTITY")
        if ((g.init.keys + g.nodes.flatMap { it.input + it.output + it.name }).any { it.startsWith("micmask/") })
            return refuse("invalid", "structure", "RESERVED_OR_CONVERTED_GRAPH")
        if (g.tensors.any { t -> t.f.any { it.tag == 13 } } || g.inputs.any { it.str(1) in g.init })
            return refuse("invalid", "structure", "EXTERNAL_OR_OVERRIDABLE_WEIGHTS")
        if (!g.root.filter { it.tag == 8 }.any { it.message().let { o -> o.str(1).isEmpty() && o.num(2) in 13..17 } })
            return refuse("unknown", "structure", "UNSUPPORTED_OPSET")
        if (g.nodes.none { it.op == "QuantizeLinear" }) return refuse("unknown", "structure", "NON_QDQ_GRAPH")
        val count = g.nodes.count { it.op == "ConvTranspose" }
        if (count !in 4..5) return refuse("unknown", "structure", "UNKNOWN_TRANSPOSE_TOPOLOGY")
        if (count != if (native) 4 else 5) return refuse("invalid", "structure", "RATE_STRUCTURE_CONFLICT")
        // Limited route never implements or enters GraphValidator's official contract.
        if (!limited) try { validate(bytes, validator) } catch (e: InvalidGraph) { return refuse("invalid", "checker", "INVALID_ONNX_GRAPH") }
        try { contract(g, frames, native, bytes, validator, !limited) } catch (e: Guard) {
            return LinkedHashMap(refuse("invalid", "structure", "STRICT_FAMILY_GUARD_REJECTED")).also {
                it["guard_exception_type"] = "ValueError"; it["guard_reason"] = e.label
            }
        }
        return LinkedHashMap(r).also { it["status"] = "structural_pass_pending_runtime"; it["stage"] = "structure"; it["code"] = "STRUCTURAL_PLAN_ONLY" }
    }

    private fun select40kGeometry(g:Graph):FamilySelection {
        expect(g.outputs.size==1 && g.outputs.single().str(1)=="audio","GEOMETRY_UNIQUE_AUDIO")
        val phone=g.inputs.singleOrNull { it.str(1)=="phone" }
        expect(phone!=null,"GEOMETRY_PHONE_INTERFACE")
        val (type,dims)=shape(phone!!)
        expect(type==1L && dims.size==3 && dims.take(2)==listOf(1L,100L) &&
            dims[2] in listOf(256L,768L),"GEOMETRY_PHONE_INTERFACE")
        val tail=g.node("audio")
        expect(tail!=null && tail.op=="Slice" && tail.input.size==5 && tail.attrs.isEmpty(),"GEOMETRY_AUDIO_CROP")
        val stop=try { g.literal(tail!!.input[2]) } catch(e:Exception) {
            throw Guard("GEOMETRY_NONCONSTANT_CROP")
        }
        expect(stop.type==7 && stop.dims.toList()==listOf(1L),"GEOMETRY_AUDIO_CROP")
        val ends=stop.longs()
        expect(ends.size==1 && ends[0] in listOf(16800L,26400L),"GEOMETRY_OUTPUT_FRAMES")
        // Full fixed IO, QDQ, unique roles, all four up geometries, native declaration,
        // FIR144/6:5/tail checks run below in the shared original contract.
        return FamilySelection(dims[2]!!,(ends[0]/480).toInt(),false)
    }

    private fun roles(g: Graph, native: String, excluded: Set<Int> = emptySet()): List<Int> {
        fun nearest(start: String): Set<Int> {
            val found = mutableSetOf<Int>(); val seen = mutableSetOf<String>(); val stack = arrayListOf(start)
            while (stack.isNotEmpty()) {
                val key = stack.removeAt(stack.lastIndex)
                if (key.isEmpty() || !seen.add(key) || key in g.init) continue
                val index = g.producer[key] ?: continue; val n = g.nodes[index]
                if (n.op in setOf("Shape", "Constant")) continue
                if (n.op == "ConvTranspose") { found.add(index); continue }
                stack.addAll(if (n.op in setOf("Conv", "QuantizeLinear", "DequantizeLinear")) n.input.take(1) else n.input)
            }
            return found
        }
        val result = arrayListOf<Int>(); var key = native
        repeat(4) {
            val parents = nearest(key)
            expect(parents.size == 1, "native48 ambiguous or missing stage dependency")
            val index = parents.single()
            expect(index !in result, "native48 repeated stage dependency")
            result.add(index); key = g.nodes[index].input[0]
        }
        expect(nearest(key).isEmpty() && result.toSet() == g.nodes.indices.filter {
            g.nodes[it].op == "ConvTranspose" && it !in excluded }.toSet(), "native48 disconnected or extra stage")
        return result.reversed()
    }
    private fun geometry(n: Node, stride: Int, kernel: Int, pad: Int, requireKernel: Boolean = false): Boolean {
        fun intsAttr(k: String, default: LongArray?, expected: LongArray): Boolean {
            val a = n.attrs[k] ?: return default?.contentEquals(expected) ?: false
            return a.num(20) == 7L && ints(a, 8).contentEquals(expected)
        }
        fun scalar(k: String, default: Long, expected: Long): Boolean {
            val a = n.attrs[k] ?: return default == expected
            return a.num(20) == 2L && a.num(3) == expected
        }
        val auto = n.attrs["auto_pad"]
        return n.f.str(7).isEmpty() && n.input.size == 3 && n.output.size == 1 &&
            intsAttr("strides", null, longArrayOf(stride.toLong())) &&
            intsAttr("kernel_shape", if (requireKernel) null else longArrayOf(kernel.toLong()), longArrayOf(kernel.toLong())) &&
            intsAttr("pads", null, longArrayOf(pad.toLong(),pad.toLong())) && scalar("group",1,1) &&
            intsAttr("dilations",longArrayOf(1),longArrayOf(1)) &&
            intsAttr("output_padding",longArrayOf(0),longArrayOf(0)) &&
            (auto == null || auto.num(20) == 3L && auto.str(4) == "NOTSET") && "output_shape" !in n.attrs
    }
    private data class Fir(val rs: Int, val cut: Int, val native: String, val weight: String)
    private fun firContract(g: Graph, frames: Int): Fir {
        fun only(n: Node, op: String): Node {
            val users = g.users(n.output[0])
            expect(users.size == 1 && users[0].op == op && users[0].input[0] == n.output[0] &&
                g.outputs.none { it.str(1) == n.output[0] }, "unexpected tail use")
            return users[0]
        }
        expect(g.outputs.size == 1,"unique FIR output")
        val tail = g.node(g.outputs[0].str(1))
        expect(tail != null && tail.op == "Slice" && tail.input.size == 5 && tail.attrs.isEmpty(), "FIR final crop")
        val flat = g.node(tail!!.input[0])
        expect(flat != null && flat.op == "Reshape" && flat.input.size == 2, "FIR final reshape")
        val cut = g.node(flat!!.input[0])
        expect(cut != null && cut.op == "Slice" && cut.input.size == 5 && cut.attrs.isEmpty(), "FIR decimation slice")
        val rs = g.node(cut!!.input[0])
        expect(rs != null && rs.output.size == 1,"FIR producer")
        only(rs!!,"Slice"); only(cut,"Reshape"); only(flat,"Slice")
        fun arr(k: String, default: LongArray, v: LongArray) = rs.attrs[k]?.let { it.num(20)==7L && ints(it,8).contentEquals(v) } ?: default.contentEquals(v)
        fun sc(k: String, d: Long, v: Long) = rs.attrs[k]?.let { it.num(20)==2L && it.num(3)==v } ?: (d==v)
        val auto = rs.attrs["auto_pad"]
        expect(rs.op=="ConvTranspose" && rs.f.str(7).isEmpty() && rs.input.size==2 &&
            arr("strides",longArrayOf(),longArrayOf(6)) && arr("pads",longArrayOf(0,0),longArrayOf(0,0)) &&
            (auto==null || auto.num(20)==3L && auto.str(4)=="NOTSET") && sc("group",1,1) &&
            arr("dilations",longArrayOf(1),longArrayOf(1)) && arr("output_padding",longArrayOf(0),longArrayOf(0)) &&
            "output_shape" !in rs.attrs,"unexpected FIR convolution")
        val h = g.literal(rs.input[1])
        expect(h.dims.toList()==listOf(1L,1L,144L) && h.type==1,"unexpected taps")
        expect(h.floatData().all { it.isFinite() },"unexpected taps")
        val source = g.node(rs.input[0]) ?: error("missing FIR source")
        expect(source.op=="Reshape" && g.constantShape(source.input[1],listOf(3L),1,1,-1) &&
            g.constantShape(flat.input[1],listOf(3L),1,1,-1),"mono reshape")
        val native = source.input[0]
        val facts = (g.inputs + g.fields.filter { it.tag==13 }.map { it.message() }).filter { it.str(1)==native }
        check(facts.size==1) { "nonunique native value_info" }
        val (type,dims) = shape(facts.single())
        expect(type==1L && dims.size==3 && (dims[0] ?: 0L) in listOf(0L,1L) && dims.drop(1)==listOf(1L,frames*400L),"unexpected native sample count")
        expect(g.constantShape(cut.input[1],listOf(1L),71) && g.constantShape(cut.input[3],listOf(1L),2) &&
            g.constantShape(cut.input[4],listOf(1L),5),"unexpected decimation")
        expect(g.constantShape(tail.input[1],listOf(1L),0) && g.constantShape(tail.input[2],listOf(1L),frames*480L) &&
            g.constantShape(tail.input[3],listOf(1L),2) && g.constantShape(tail.input[4],listOf(1L),1),"unexpected tier crop")
        if (cut.input[2] in g.init) expect(g.constantShape(cut.input[2],listOf(1L),71+frames*2400L),"unexpected FIR stop")
        else {
            var key = cut.input[2]
            for ((op,v) in listOf("Unsqueeze" to 0L,"Add" to 71L,"Mul" to 6L,"Gather" to 2L)) {
                val n = g.node(key) ?: error("missing dynamic stop node")
                val dimsExpected = if (op=="Unsqueeze") listOf(1L) else emptyList()
                expect(n.op==op && g.constantShape(n.input[1],dimsExpected,v),"dynamic FIR stop")
                if (op=="Gather") expect(n.attrs["axis"]?.num(3)?.let { it==0L } ?: true,"length axis")
                key = n.input[0]
            }
            val sh = g.node(key) ?: error("missing length shape")
            expect(sh.op=="Shape" && sh.attrs.isEmpty() && sh.input[0]==native,"FIR length source")
        }
        return Fir(g.nodes.indexOf(rs),g.nodes.indexOf(cut),native,rs.input[1])
    }
    private fun contract(g: Graph, frames: Int, native: Boolean, bytes: ByteArray, validator: GraphValidator?, official: Boolean = true): List<Int> {
        if (native && official) validate(bytes,validator) // _native48_contract's original checker call.
        val wave: Node; val excluded: Set<Int>
        if (native) {
            val tail = g.node("audio")
            expect(tail!=null && tail.op=="Slice" && tail.input.size==5 && tail.attrs.isEmpty(),"native48 final crop")
            expect(g.constantShape(tail!!.input[1],listOf(1L),0) && g.constantShape(tail.input[2],listOf(1L),frames*480L) &&
                g.constantShape(tail.input[3],listOf(1L),2) && g.constantShape(tail.input[4],listOf(1L),1),"native48 crop bounds")
            val flat = g.node(tail.input[0])
            expect(flat!=null && flat.op=="Reshape" && flat.input.size==2 &&
                g.constantShape(flat.input[1],listOf(3L),1,1,-1) && g.users(flat.output[0]).size==1,"native48 mono reshape")
            val w = g.node(flat!!.input[0])
            expect(w!=null && w.op=="Tanh" && w.input.size==1 && w.output.size==1 && g.users(w.output[0]).size==1,"native48 native wave")
            wave=w!!; excluded=emptySet()
        } else {
            val f = firContract(g,frames); val w = g.node(f.native)
            expect(w!=null && w.op=="Tanh","40k native wave")
            wave=w!!; excluded=setOf(f.rs)
        }
        val roles=roles(g,wave.output[0],excluded)
        for ((i,index) in roles.withIndex()) {
            val n=g.nodes[index]
            if (native) expect(n.f.str(7).isEmpty() && n.input.size==3 && n.output.size==1,"native48 up interface")
            val stride=if(i==0 && native)12 else if(i<2)10 else 2
            val kernel=if(native && i==0)24 else if(native && i==1)20 else if(i<2)16 else 4
            val pad=(kernel-stride)/2
            expect(geometry(n,stride,kernel,pad,native) && (!native || n.attrs.keys.all {
                it in setOf("strides","kernel_shape","pads","group","dilations","output_padding","auto_pad") }),
                if(native)"native48 up geometry" else "40k up geometry")
            for ((k,dims) in listOf(n.input[1] to listOf((512 shr i).toLong(),(256 shr i).toLong(),kernel.toLong()), n.input[2] to listOf((256 shr i).toLong()))) {
                val t=g.init[k]
                expect(t!=null && t.type==1 && t.dims.toList()==dims,if(native)"native48 weights" else "40k up weights")
                expect(t!!.floatData().all { it.isFinite() } && (!native || g.users(k).size==1),if(native)"shared/invalid up weights" else "40k up weights")
            }
            expect(g.users(n.output[0]).size==1 && g.outputs.none { it.str(1)==n.output[0] },if(native)"up consumers" else "40k up consumers")
        }
        if (native) {
            val facts=g.fields.filter { it.tag==13 && it.message().str(1)==wave.output[0] }.map { it.message() }
            expect(facts.size==1,"native48 native shape conflict")
            val (type,dims)=shape(facts.single())
            expect(type==1L && dims.size==3 && dims.drop(1)==listOf(1L,frames*480L) && (dims[0]==null || dims[0]==1L),"native48 native shape conflict")
        }
        return roles
    }

    fun rewrite(source: ByteArray, validator: GraphValidator?): Candidate {
        val owned=source.copyOf()
        val p=planOwned(owned,validator)
        if(p["status"]!="structural_pass_pending_runtime") throw ConversionException(p)
        try {
            val native=p["family"]=="native48"
            val frames=p["frames"] as Int
            val g=Graph(parse(owned))
            val roleIndices=contract(g,frames,native,owned,validator)
            val candidate=rewriteGraph(g,frames,native,roleIndices)
            validate(candidate,validator)
            return Candidate(candidate,p)
        } catch(e: Exception) {
            val failed=LinkedHashMap(p)
            failed["status"]="rewrite_failed";failed["stage"]="rewrite";failed["code"]="REWRITE_EXCEPTION"
            throw ConversionException(failed,e)
        }
    }
    private fun rewriteGraph(g: Graph, frames: Int, native: Boolean, roleIndices: List<Int>): ByteArray {
        val nodes=g.nodes; val init=g.init
        val added=ArrayList<ByteArray>()
        val addedTensor=ArrayList<ByteArray>()
        fun tensor(name:String,type:Long,shape:LongArray,raw:ByteArray):String {
            addedTensor.add(join(shape.map{num(1,it)}+listOf(num(2,type),str(8,name),fld(9,raw))))
            return name
        }
        fun longs(name:String,v:LongArray):String {
            val b=ByteBuffer.allocate(v.size*8).order(ByteOrder.LITTLE_ENDIAN)
            v.forEach{b.putLong(it)}
            return tensor(name,7,longArrayOf(v.size.toLong()),b.array())
        }
        fun floats(name:String,shape:LongArray,v:FloatArray):String {
            val b=ByteBuffer.allocate(v.size*4).order(ByteOrder.LITTLE_ENDIAN)
            v.forEach{b.putFloat(it)}
            return tensor(name,1,shape,b.array())
        }
        fun attr(k:String,v:LongArray):ByteArray =
            str(1,k)+join(v.map{num(8,it)})+num(20,7)
        fun node(name:String,kind:String,ins:List<String>,out:String=name,attrs:List<ByteArray> = emptyList()):String {
            added.add(join(ins.map{str(1,it)}+listOf(str(2,out),str(3,name),str(4,kind))+attrs.map{fld(5,it)}))
            return out
        }
        val replacement=HashMap<Int,List<ByteArray>>()
        val removedWeights=HashSet<String>()
        for(stage in 1..3) {
            val n=nodes[roleIndices[stage]]
            n.basic(3)
            val stride=if(stage==1)10 else 2
            val kernel=if(stage==1) { if(native)20 else 16 } else 4
            val crop=(kernel-stride)/2
            n.attr("strides",longArrayOf(stride.toLong()));n.attr("kernel_shape",longArrayOf(kernel.toLong()))
            n.attr("pads",longArrayOf(crop.toLong(),crop.toLong()))
            n.attr("group",longArrayOf(1));n.attr("dilations",longArrayOf(1));n.attr("output_padding",longArrayOf(0))
            // Family guard above follows Python's distinct 40k/native48 attr policy.
            require(n.attrs["auto_pad"]?.str(4) in listOf(null,"NOTSET"))
            val ci=512 shr stage;val co=ci/2
            val w=init.getValue(n.input[1]);val b=init.getValue(n.input[2])
            require(w.dims.contentEquals(longArrayOf(ci.toLong(),co.toLong(),kernel.toLong())) && b.dims.contentEquals(longArrayOf(co.toLong())))
            val wt=w.floatData();val bias=b.floatData()
            val pack=FloatArray(wt.size);var pos=0
            for(half in 0..1)for(o in 0 until co)for(k in half*stride until if(half==0)stride else kernel)
                for(i in 0 until ci)pack[pos++]=wt[(i*co+o)*kernel+k]
            val tag="micmask/up$stage/"
            added.clear()
            val proj=node(tag+"columns","MatMul",listOf(floats(tag+"w",longArrayOf((co*kernel).toLong(),ci.toLong()),pack),n.input[0]))
            val split=longs(tag+"split_sizes",longArrayOf((co*stride).toLong(),(co*(kernel-stride)).toLong()))
            // Split has two outputs.
            added.add(join(listOf(str(1,proj),str(1,split),str(2,tag+"lo"),str(2,tag+"hi"),str(3,tag+"split"),str(4,"Split"),
                fld(5,str(1,"axis")+num(3,1)+num(20,2)))))
            val flat=longs(tag+"flat",longArrayOf(1,co.toLong(),-1))
            fun align(key:String,x:String,width:Int,shift:Int):String {
                var v=node(tag+key+"4","Reshape",listOf(x,longs(tag+key+"shape",longArrayOf(1,co.toLong(),width.toLong(),-1))))
                v=node(tag+key+"t","Transpose",listOf(v),attrs=listOf(attr("perm",longArrayOf(0,1,3,2))))
                if(width<stride)v=node(tag+key+"full","Pad",listOf(v,longs(tag+"extend",longArrayOf(0,0,0,0,0,0,0,(stride-width).toLong()))))
                v=node(tag+key+"1","Reshape",listOf(v,flat))
                return node(tag+key+"shift","Pad",listOf(v,longs(tag+key+"crop",longArrayOf(0,0,-shift.toLong(),0,0,shift.toLong()))))
            }
            val left=align("a",tag+"lo",stride,crop)
            val right=align("b",tag+"hi",kernel-stride,crop-stride)
            val mixed=node(tag+"overlap","Add",listOf(left,right))
            node(tag+"out","Add",listOf(mixed,floats(tag+"bias",longArrayOf(1,co.toLong(),1),bias)),n.output.single())
            replacement[roleIndices[stage]]=added.toList()
            removedWeights.addAll(n.input.drop(1))
        }
        var removedValue: String? = null
        if (!native) {
        val f = firContract(g, frames)
        val rs=nodes[f.rs]; val cut=nodes[f.cut]
        val taps=g.literal(f.weight).floatData()
        removedValue=rs.output.single()
        added.clear();val tag="micmask/fir/"
        fun c(k:String,vararg v:Long)=longs(tag+k,v)
        fun op(k:String,kind:String,vararg ins:String)=node(tag+k,kind,ins.toList())
        fun section(k:String,x:String,lo:LongArray,hi:LongArray)=op(k,"Slice",x,longs(tag+k+"_lo",lo),longs(tag+k+"_hi",hi))
        val pad=op("pad","Pad",rs.input[0],c("pads",0,0,12,0,0,13))
        val grid=op("grid","Reshape",pad,c("rows",-1,5))
        val phases=node(tag+"phases","Transpose",listOf(grid),attrs=listOf(attr("perm",longArrayOf(1,0))))
        val left=section("left",phases,longArrayOf(0,0),longArrayOf(5,-1))
        val right=section("right",phases,longArrayOf(0,1),longArrayOf(5,Long.MAX_VALUE))
        val bank=node(tag+"bank","Concat",listOf(left,right),attrs=listOf(str(1,"axis")+num(3,0)+num(20,2)))
        var acc=""
        for(k in 0 until 24) {
            val q=(23-k)/5;val r=(23-k)%5
            val x=section("x$k",bank,longArrayOf(r.toLong(),q.toLong()),longArrayOf((r+6).toLong(),if(q<4)(q-4).toLong() else Long.MAX_VALUE))
            val w=floats(tag+"h$k",longArrayOf(6,1),FloatArray(6){taps[k*6+5-it]})
            val term=op("term$k","Mul",x,w)
            acc=if(k==0)term else op("sum$k","Add",acc,term)
        }
        val inter=node(tag+"samples","Transpose",listOf(acc),attrs=listOf(attr("perm",longArrayOf(1,0))))
        node(tag+"out","Reshape",listOf(inter,c("shape",1,1,-1)),cut.output.single())
        replacement[f.rs]=added.toList();replacement[f.cut]=emptyList();removedWeights.add(rs.input[1])
        }
        val newNodes=nodes.flatMapIndexed { index,n -> replacement[index] ?: listOf(join(n.f.map { it.raw() })) }
        val used=newNodes.flatMap{Node(parse(it)).input}.toSet() + (g.inputs+g.outputs).map { it.str(1) }
        val graph=ArrayList<ByteArray>()
        graph.addAll(newNodes.map{fld(1,it)})
        for(f in g.fields)when(f.tag) {
            1 -> {}
            5 -> if(f.message().str(8) !in removedWeights || f.message().str(8) in used)graph.add(f.raw())
            13 -> if(f.message().str(1)!=removedValue)graph.add(f.raw())
            else -> graph.add(f.raw())
        }
        graph.addAll(addedTensor.map{fld(5,it)})
        return join(g.root.filter{it.tag!=7}.map{it.raw()}+fld(7,join(graph)))
    }



    const val RANDOM_DIAGNOSTIC_VERSION = "ort-poly-random-replay-v1"
    data class CapturedRandomShape(val outputTensor: String, val elementType: Int, val dimensions: List<Long>)
    data class RandomRole(val outputTensor: String, val operator: String, val consumerInputSlots: Int)
    class RandomReplay internal constructor(source: ByteArray, candidate: ByteArray, inputs: List<CapturedRandomShape>) {
        private val specs=inputs.map { it.copy(dimensions=it.dimensions.toList()) }
        val inputs get()=specs.map { it.copy(dimensions=it.dimensions.toList()) }
        private val s=source.copyOf(); private val c=candidate.copyOf()
        fun sourceBytes()=s.copyOf()
        fun candidateBytes()=c.copyOf()
        val diagnosticOnly=true
    }
    class RandomDiagnostic private constructor(source: ByteArray, candidate: ByteArray, capture: ByteArray,
        randoms: List<RandomRole>, val validationVersion:String, val frames:Int, private val makeReplay: (List<CapturedRandomShape>)->RandomReplay) {
        val outputSamples:Int get()=frames*480
        private val s=source.copyOf(); private val c=candidate.copyOf(); private val cap=capture.copyOf()
        private val roles=randoms.toList()
        val randoms get()=roles.toList()
        fun sourceFormalBytes()=s.copyOf()
        fun candidateFormalBytes()=c.copyOf()
        fun sourceCaptureBytes()=cap.copyOf()
        fun replay(captured: List<CapturedRandomShape>)=makeReplay(captured.map { it.copy(dimensions=it.dimensions.toList()) })
        val diagnosticOnly=true
        companion object {
            internal fun create(s:ByteArray,c:ByteArray,cap:ByteArray,r:List<RandomRole>,v:String,n:Int,f:(List<CapturedRandomShape>)->RandomReplay)=RandomDiagnostic(s,c,cap,r,v,n,f)
        }
    }
    private fun diagnosticAlive() {
        if(Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("random diagnostic cancelled")
    }
    private fun diagnosticValue(name:String,dims:List<Long>):ByteArray =
        str(1,name)+fld(2,fld(1,num(1,1)+fld(2,join(dims.map { fld(1,num(1,it)) }))))
    private fun diagnosticGraph(g:Graph, fields:List<ByteArray>) =
        join(g.root.filter { it.tag!=7 }.map { it.raw() }+fld(7,join(fields)))
    private fun diagnosticAttributes(n:Node) {
        val required=if(n.op=="RandomUniform") setOf("dtype","shape") else setOf("dtype")
        val defaults=if(n.op=="RandomUniform") mapOf("low" to 0f,"high" to 1f) else mapOf("mean" to 0f,"scale" to 1f)
        val raw=n.f.filter { it.tag==5 }.map { it.message() }
        require(raw.size==n.attrs.size && n.attrs.keys.containsAll(required) &&
            n.attrs.keys.all { it in required || it in defaults }) { "DIAGNOSTIC_RANDOM_ATTRIBUTES" }
        for((name,expected) in defaults) n.attrs[name]?.let { a ->
            val value=a.singleOrNull { it.tag==2 }
            require(a.num(20)==1L && value!=null && value.wire==5 &&
                ByteBuffer.wrap(value.bytes()).order(ByteOrder.LITTLE_ENDIAN).float.toRawBits()==expected.toRawBits()) { "DIAGNOSTIC_RANDOM_DISTRIBUTION" }
        }
    }
    private fun diagnosticConsumers(a:Graph,b:Graph,key:String):Int {
        fun slots(g:Graph)=g.nodes.flatMap { q -> q.input.mapIndexedNotNull { i,v ->
            if(v==key) join(q.f.map { it.raw() }) to i else null
        } }
        val sa=slots(a);val sb=slots(b)
        require(sa.isNotEmpty() && sa.size==sb.size && sa.indices.all {
            sa[it].second==sb[it].second && sa[it].first.contentEquals(sb[it].first)
        }) { "DIAGNOSTIC_CONSUMER_MAPPING" }
        return sa.size
    }
    private fun diagnosticProducer(n:Node,other:Node) {
        require(n.output==other.output && join(n.f.map { it.raw() }).contentEquals(join(other.f.map { it.raw() }))) { "DIAGNOSTIC_RANDOM_FIELDS" }
    }
    /** Source-owned pair. No supplied candidate, seed, array data, session or filesystem. */
    fun prepareRandomDiagnosticLimited(source:ByteArray):RandomDiagnostic {
        return prepareRandomDiagnosticOwned(source,false)
    }
    fun prepareRandomDiagnosticLimitedV2(source:ByteArray):RandomDiagnostic {
        return prepareRandomDiagnosticOwned(source,true)
    }
    private fun prepareRandomDiagnosticOwned(source:ByteArray,v2:Boolean,geometryOnly:Boolean=false):RandomDiagnostic {
        diagnosticAlive()
        val original=source.copyOf()
        // Census before expensive rewrite; malformed identities are still rejected by the unchanged B path.
        require(original.isNotEmpty() && original.size<=192*1024*1024) { "model size" }
        val pre=Graph(parse(original))
        val pending=pre.nodes.filter { it.op.startsWith("Random") || it.op=="Multinomial" || it.op=="Bernoulli" }
        require(pending.size==3 && pending.count { it.op=="RandomUniform" }==1 && pending.count { it.op=="RandomNormalLike" }==2) { "DIAGNOSTIC_RANDOM_FAMILY" }
        for(n in pending) {
            require(n.output.size==1 && n.output[0].isNotEmpty() && n.f.str(7).isEmpty()) { "DIAGNOSTIC_RANDOM_IDENTITY" }
            diagnosticAttributes(n)
            require(n.numbers("dtype",longArrayOf()).contentEquals(longArrayOf(1))) { "DIAGNOSTIC_RANDOM_TYPE" }
            require(n.input.size==(if(n.op=="RandomUniform") 0 else 1)) { "DIAGNOSTIC_RANDOM_ARITY" }
            require(pre.nodes.any { n.output[0] in it.input }) { "DIAGNOSTIC_RANDOM_CONSUMERS" }
            if(n.op=="RandomUniform") require(n.numbers("shape",longArrayOf()).contentEquals(longArrayOf(1,1,1))) { "DIAGNOSTIC_UNIFORM_SHAPE" }
        }
        val converted=if(geometryOnly)rewriteLimitedOwned(original,true,geometryOnly=true)
            else if(v2)rewriteLimitedV2(original) else rewriteLimited(original)
        val frames=converted.plan["frames"] as Int
        require(frames in listOf(35,55)) { "DIAGNOSTIC_FRAME_CONTRACT" }
        val candidate=converted.bytes.copyOf()
        val a=Graph(parse(original));val b=Graph(parse(candidate))
        fun randoms(g:Graph)=g.nodes.filter { it.op.startsWith("Random") || it.op=="Multinomial" || it.op=="Bernoulli" }
        val ra=randoms(a);val rb=randoms(b)
        require(ra.size==3 && rb.size==3) { "DIAGNOSTIC_RANDOM_COUNT" }
        require(ra.count { it.op=="RandomUniform" }==1 && ra.count { it.op=="RandomNormalLike" }==2) { "DIAGNOSTIC_RANDOM_FAMILY" }
        val roles=ra.map { n ->
            diagnosticAlive()
            require(n.output.size==1 && n.output.single().isNotEmpty() && n.f.str(7).isEmpty()) { "DIAGNOSTIC_RANDOM_IDENTITY" }
            val key=n.output.single()
            val other=rb.singleOrNull { it.output==n.output } ?: error("DIAGNOSTIC_RANDOM_MAPPING")
            diagnosticProducer(n,other)
            diagnosticAttributes(n)
            require(n.numbers("dtype",longArrayOf()).contentEquals(longArrayOf(1))) { "DIAGNOSTIC_RANDOM_TYPE" }
            require(n.input.size==(if(n.op=="RandomUniform") 0 else 1)) { "DIAGNOSTIC_RANDOM_ARITY" }
            if(n.op=="RandomUniform") require(n.numbers("shape",longArrayOf()).contentEquals(longArrayOf(1,1,1))) { "DIAGNOSTIC_UNIFORM_SHAPE" }
            val consumerCount=diagnosticConsumers(a,b,key)
            require((a.inputs+a.outputs+b.inputs+b.outputs).none { it.str(1)==key } && key !in a.init && key !in b.init) { "DIAGNOSTIC_IO_COLLISION" }
            RandomRole(key,n.op,consumerCount)
        }.toList()
        val keys=roles.map { it.outputTensor }.toSet()
        require(keys.size==3) { "DIAGNOSTIC_DUPLICATE_RANDOM" }
        // Rank is deliberately unspecified here. Replay requires actual runtime metadata.
        val capture=diagnosticGraph(a,a.fields.map { it.raw() }+roles.map {
            fld(12,str(1,it.outputTensor)+fld(2,fld(1,num(1,1))))
        })
        return RandomDiagnostic.create(original,candidate,capture,roles,
            if(geometryOnly)GEOMETRY40K_VERSION else if(v2)LIMITED_V2_VERSION else LIMITED_VERSION,frames) { observed ->
            diagnosticAlive()
            require(observed.size==3 && observed.map { it.outputTensor }.toSet()==keys) { "DIAGNOSTIC_CAPTURE_IDENTITIES" }
            val specs=roles.map { role -> observed.single { it.outputTensor==role.outputTensor } }
            var total=0L
            for((i,s) in specs.withIndex()) {
                require(s.elementType==1 && s.dimensions.size in 1..4 && s.dimensions.all { it>0 } && s.dimensions.first()==1L) { "DIAGNOSTIC_CAPTURE_SHAPE_TYPE" }
                var count=1L
                for(d in s.dimensions) { require(d<=8000000 && count<=8000000/d) { "DIAGNOSTIC_CAPTURE_BUDGET" };count*=d }
                total+=count;require(total<=16000000) { "DIAGNOSTIC_CAPTURE_BUDGET" }
                if(roles[i].operator=="RandomUniform") require(s.dimensions==listOf(1L,1L,1L)) { "DIAGNOSTIC_UNIFORM_CAPTURE_SHAPE" }
                for(g in listOf(a,b)) for(v in g.fields.filter { it.tag==13 && it.message().str(1)==s.outputTensor }) {
                    val (t,ds)=shape(v.message());require(t==1L && ds.size==s.dimensions.size && ds.indices.all { ds[it]==null || ds[it]==s.dimensions[it] }) { "DIAGNOSTIC_CAPTURE_DECLARATION_CONFLICT" }
                }
            }
            fun replayGraph(g:Graph):ByteArray {
                val fields=g.fields.filterNot { it.tag==1 && Node(it.message()).output.any { out -> out in keys } }.map { it.raw() }+
                    specs.map { fld(11,diagnosticValue(it.outputTensor,it.dimensions)) }
                return diagnosticGraph(g,fields)
            }
            val sr=replayGraph(a);val cr=replayGraph(b)
            diagnosticAlive()
            RandomReplay(sr,cr,specs.map { it.copy(dimensions=it.dimensions.toList()) })
        }
    }

}
