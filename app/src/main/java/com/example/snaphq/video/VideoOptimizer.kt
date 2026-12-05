private fun startDecoder(plan: DecoderPlan) {
    createDecoderSurface()

    // 1. نحاول أولاً بدون طلب تحويل SDR (لتجنب فشل التخصيص)
    if (tryConfigureDecoder(plan, requestSdr = false)) {
        return
    }
    
    // 2. إذا فشل، نعيد المحاولة مع طلب التحويل (إذا كانت الخطة تسمح بذلك)
    if (plan.requestSdrTransfer) {
        Log.w(TAG, "Retrying decoder ${plan.candidate.name} WITH SDR transfer request")
        try { decoder?.release() } catch (_: Exception) {}
        createDecoderSurface() // ننشئ Surface جديدة لأن القديمة قد تلوثت
        
        if (tryConfigureDecoder(plan, requestSdr = true)) {
            return
        }
    }
    
    throw IllegalStateException("Failed to configure decoder ${plan.candidate.name}")
}

private fun tryConfigureDecoder(plan: DecoderPlan, requestSdr: Boolean): Boolean {
    return try {
        val format = freshVideoFormat()
        format.setString(MediaFormat.KEY_MIME, plan.candidate.mime)
        if (requestSdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }

        val codec = MediaCodec.createByCodecName(plan.candidate.name)
        decoder = codec
        codec.configure(format, decoderSurface, null, 0)
        
        // التحقق الفعلي من الدعم (كما تفعل AOSP)
        if (requestSdr) {
            val actualRequest = codec.inputFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, 0)
            if (actualRequest != MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
                Log.w(TAG, "Decoder ${plan.candidate.name} rejected SDR request")
                codec.stop(); codec.release()
                decoder = null
                return false
            }
        }
        
        codec.start()
        true
    } catch (e: Exception) {
        Log.w(TAG, "Configure failed (requestSdr=$requestSdr): ${e.message}")
        try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
        decoder = null
        false
    }
}
