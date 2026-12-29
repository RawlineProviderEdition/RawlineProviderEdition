package app.rawline.mobile.outbound.types
import app.rawline.mobile.outbound.*
import app.rawline.mobile.outbound.json.*
import app.rawline.mobile.outbound.link.*
import app.rawline.mobile.bg.carrier.*
import java.util.UUID

class OlcRtc:Outbound("olcrtc"),NativeCarrier {
    override val carrierKind get()=CarrierKind.OLCRTC
    override val isTcpOnlyBridge: Boolean get() = tcpOnly(data.string("provider"), data.string("transport"))
    var deviceId=UUID.randomUUID().toString()
    private var data=JsonObject()
    override fun displayType()="olcRTC"
    override fun parseFromJson(obj:JsonObject):Boolean {
        data=obj.copy();name=obj.string("name").ifEmpty { obj.string("tag") }
        if(RelayImportDefaults.active) {
            if(!data.contains("dns")) data["dns"]=RelayImportDefaults.text("olcrtc","dns")
            // The bridge's own value stays unwritten: a link imported before keeps its identity.
            val prefix=when(data.string("transport")) { "vp8channel" -> "vp8-";"seichannel" -> "";else -> null }
            if(prefix!=null) {
                val options=if(prefix.isEmpty()) data.obj("options").copy() else vp8Options(data.obj("options"))
                for(key in listOf(prefix+"fps",prefix+"batch"))
                    if(!options.contains(key) && !RelayImportDefaults.isBuiltin("olcrtc",key)) options[key]=RelayImportDefaults.text("olcrtc",key)
                if(options.isNotEmpty()) data["options"]=options
            }
        }
        for((key,value) in listOf("provider" to "jitsi","transport" to "datachannel","dns" to "8.8.8.8:53")) if(!data.contains(key)) data[key]=value
        if(data.string("transport")=="vp8channel" && data.contains("options")) data["options"]=vp8Options(data.obj("options"))
        if(obj.string("device_id").isNotEmpty()) deviceId=obj.string("device_id")
        val room=data.string("room");val url=LinkParser.parse(if(isUrl(room)) room else "https://"+room)
        server=url.host.ifEmpty { data.string("provider") };serverPort=443
        return valid()
    }
    private fun valid():Boolean {
        val provider=data.string("provider");val transport=data.string("transport");val room=data.string("room")
        if(provider !in listOf("jitsi","telemost","wbstream","vkcalls","vkteams","mtslink","dion","salutejazz","max","ktalk","bitrix24") || transport !in listOf("datachannel","vp8channel","seichannel","videochannel")) return false
        if(provider in listOf("vkcalls","vkteams","mtslink","dion") && transport!="vp8channel") return false
        if(provider in listOf("salutejazz","max","ktalk","bitrix24") && transport!="datachannel") return false
        if(provider=="max" && data.string("token").isBlank()) return false
        if(provider=="telemost" && transport in listOf("datachannel","seichannel")) return false
        if(provider=="wbstream" && transport=="datachannel" && data.string("token").isEmpty()) return false
        if(room.isBlank() || room.any { it in "\r\n" } || !data.string("key").matches(Regex("[0-9a-fA-F]{64}"))) return false
        if(provider=="jitsi") {
            val url=LinkParser.parse(if(isUrl(room)) room else "https://"+room)
            if(!url.isValid || !url.scheme.equals("https",ignoreCase=true) || url.host.isEmpty() || url.path.length<2 || url.userName.isNotEmpty()) return false
        }
        // As upstream auth/bitrix24 ParseRoom reads it: <portal>/<conference> or the whole conference link.
        if(provider=="bitrix24" && !BITRIX_ROOM.matches(room.trim())) return false
        val dns=LinkParser.parse("tcp://"+data.string("dns"))
        if(!dns.isValid || dns.host.isEmpty() || dns.port !in 1..65535 || dns.path.isNotEmpty() || dns.userName.isNotEmpty()) return false
        val options=data.obj("options")
        val limits=mapOf("vp8-fps" to 1..120,"vp8-batch" to 1..64,"fps" to 1..120,"batch" to 1..64,"frag" to 1..65535,"ack-ms" to 1..60000,
            "video-w" to 1..4096,"video-h" to 1..4096,"video-fps" to 1..120,"video-qr-size" to 0..65535,"video-tile-module" to 1..270,"video-tile-rs" to 0..200)
        for((key,value) in options) {
            if(key=="video-codec") { if(value !in listOf("qrcode","tile")) return false }
            else if(key=="video-qr-recovery") { if(value !in listOf("low","medium","high","highest")) return false }
            else { val number=value.toString().toIntOrNull() ?: return false;val range=limits[key] ?: return false;if(number !in range) return false }
        }
        // The bridge sizes a tile stream 1080 x 1080 when the link leaves the size out.
        if(options.string("video-codec")=="tile" && listOf("video-w","video-h").any { options.contains(it) && options[it].toString()!="1080" }) return false
        return true
    }
    // olcrtc://PROVIDER?TRANSPORT[<k=v&...>]@ROOM#KEY[%DEVICE][$LABEL], the grammar of the upstream link package.
    override fun parseFromLink(link:String):Boolean {
        val trimmed=link.trim().removePrefix("\uFEFF").trim()
        if(!trimmed.startsWith("olcrtc://",ignoreCase=true) || trimmed.length>16384 || trimmed.any { it in "\r\n" }) return false
        val text=trimmed.substring(9);val question=text.indexOf('?');val at=text.indexOf('@',question+1)
        if(question<1 || at<=question) return false
        val hash=keyStart(text,at)
        if(hash<=at) return false
        val tail=text.substring(hash+1);val dollar=tail.indexOf('$');val keyEnd=if(dollar<0) tail.length else dollar
        val percent=tail.substring(0,keyEnd).indexOf('%')
        // The device after '%' is the issuing app's client id: this install keeps its own.
        val key=tail.substring(0,if(percent<0) keyEnd else percent).trim()
        val room=text.substring(at+1,hash).trim()
        val obj=jsonObjectOf("type" to type,"provider" to text.substring(0,question).trim().lowercase(),"room" to if(isUrl(room)) room else LinkCodec.decodeFully(room),
            "key" to key,"name" to if(dollar<0) "" else LinkCodec.decodeFully(tail.substring(dollar+1).trim()))
        var spec=text.substring(question+1,at).trim();val bracket=spec.indexOf('<')
        if(bracket>=0) {
            if(!spec.endsWith('>')) return false
            val query=LinkParser.parse("https://options.invalid/?"+spec.substring(bracket+1,spec.length-1)).query
            val options=JsonObject()
            for((rawKey,value) in query.items) {
                val option=LinkCodec.decodeFully(rawKey).trim().lowercase()
                if(options.contains(option)) return false
                if(option !in listOf("video-bitrate","video-hw")) options[option]=LinkCodec.decodeFully(value).trim()
            }
            obj["options"]=options;spec=spec.substring(0,bracket).trim()
        }
        obj["transport"]=TRANSPORT_ALIASES[spec.lowercase()] ?: spec.lowercase();return parseFromJson(obj)
    }
    override fun exportToJson()=data.copy().also { it["type"]=type;it["name"]=name;it["device_id"]=deviceId }
    override fun exportIdentity()=exportToJson().also { it.remove("name");it.remove("tag");it.remove("device_id") }
    override fun exportToLink():String {
        // The URI has no field for an account token, a channel or a resolver: such a profile travels as JSON.
        if(!valid() || data.string("token").isNotEmpty() || data.string("channel").isNotEmpty() || data.string("dns")!=DEFAULT_DNS) return ""
        var spec=data.string("transport")
        val options=data.obj("options")
        if(options.isNotEmpty()) spec+="<"+options.sortedKeys().joinToString("&") { it+"="+LinkCodec.percentEncodeAll(options[it].toString()) }+">"
        val room = data.string("room")
        val linkRoom = if (isUrl(room)) room else LinkCodec.percentEncodeAll(room)
        return "olcrtc://"+data.string("provider")+"?"+spec+"@"+linkRoom+"#"+data.string("key")+if(name.isEmpty()) "" else "$"+LinkCodec.percentEncodeAll(name)
    }
    override fun build(ctx:BuildContext)=BuildResult(JsonObject(),"olcRTC requires a prepared native transport bridge")
    companion object {
        private val BITRIX_ROOM=Regex("""^(https://)?[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.bitrix24\.(ru|by|kz|com|de|eu|es|fr|it|pl|uk|in|com\.br|com\.tr)/(video/)?[A-Za-z0-9]{4,32}/?([?#].*)?$""",RegexOption.IGNORE_CASE)
        private const val DEFAULT_DNS="8.8.8.8:53"
        private fun isUrl(room:String)=room.startsWith("https://",ignoreCase=true)
        private fun isHex(c:Char)=c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
        /**
         * The '#' that opens the key: the first one after the room followed by exactly 64 hex digits and then
         * the end, '%' or '$'. A room URL may carry its own '#', and a later key-like '#' sits in the label.
         * Without such a '#' it is the first one, as upstream reads it, and validation refuses the key.
         */
        internal fun keyStart(text:String,at:Int):Int {
            var i=text.indexOf('#',at+1);val first=i
            while(i>=0) {
                val end=i+65
                if(end<=text.length && (i+1 until end).all { isHex(text[it]) }) {
                    val rest=text.substring(end).trimStart()
                    if(rest.isEmpty() || rest[0]=='%' || rest[0]=='$') return i
                }
                i=text.indexOf('#',i+1)
            }
            return first
        }
        /**
         * VP8 reads vp8-fps and vp8-batch. Links and older profiles also write fps and batch: the full name wins,
         * a value that is not a number falls back to the default and the rest is clamped, as the upstream app reads it.
         */
        internal fun vp8Options(options:JsonObject):JsonObject {
            val out=options.copy()
            for((full,short,range) in listOf(Triple("vp8-fps","fps",1..120),Triple("vp8-batch","batch",1..64))) {
                // Numbers first, then the full name's priority (upstream link.parseTransport): vp8-fps=x&fps=25 is 25.
                val number=(if(out.contains(full)) vp8Number(out[full]) else null) ?: (if(out.contains(short)) vp8Number(out[short]) else null)
                out.remove(short);out.remove(full)
                number?.let { out[full]=it.coerceIn(range.first.toLong(),range.last.toLong()).toString() }
            }
            return out
        }
        /** A whole number that fits in 32 bits, as the pinned olcRTC link package reads it; null for anything else, an overflow included. */
        private fun vp8Number(value:Any?):Long? {
            val text=value?.toString()?.trim().orEmpty()
            if(!text.matches(Regex("[+-]?\\d+"))) return null
            return text.toIntOrNull()?.toLong()
        }
        /** Only VP8 and the DataChannel of WB Stream, SaluteJazz and Bitrix24 carry UDP; the other channels carry TCP alone. */
        fun tcpOnly(provider:String,transport:String)=transport!="vp8channel" &&
            !(transport=="datachannel" && provider in listOf("wbstream","salutejazz","bitrix24"))
        /** Short names some subscriptions use in place of the transport ids of the URI convention. */
        private val TRANSPORT_ALIASES=mapOf("dc" to "datachannel","data" to "datachannel","vp8" to "vp8channel","sei" to "seichannel","video" to "videochannel")
    }
    override fun privateConfig(port:Int,udpPort:Int,credentials:CarrierBridgeCredentials)=exportToJson().also {
        require(valid() && deviceId.isNotBlank());it["socks"]="127.0.0.1:$port";it["socks_user"]=credentials.username;it["socks_pass"]=credentials.password
    }
}
