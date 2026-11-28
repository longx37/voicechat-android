package local.voicechat.android.speech

/** Same independent-CFG Euler update as the original Small sampling loop. */
object EulerSampler {
    fun time(step: Int, steps: Int): Float = (1f - step.toFloat() / steps) * 0.999f
    fun advance(latent: FloatArray, velocities: FloatArray, batch: Int, scales: FloatArray, dt: Float) {
        require(batch == 1 || batch == scales.size + 1)
        require(velocities.size == latent.size * batch)
        for (i in latent.indices) {
            val conditional = velocities[i]
            var velocity = conditional
            for (b in 1 until batch) velocity += scales[b - 1] * (conditional - velocities[b * latent.size + i])
            latent[i] += velocity * dt
        }
    }
}
