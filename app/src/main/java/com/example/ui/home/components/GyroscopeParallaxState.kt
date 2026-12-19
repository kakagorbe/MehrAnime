package com.example.ui.home.components

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.round

@Immutable
data class ParallaxOffset(
  val x: Float = 0f,
  val y: Float = 0f,
)

/** Shared zero offset for cards/sections with no gyroscope input. */
val ZeroParallaxOffsetState: State<ParallaxOffset> =
  object : State<ParallaxOffset> {
    override val value: ParallaxOffset = ParallaxOffset()
  }

/**
 * Observes device orientation/gyroscope via SensorManager while the lifecycle is RESUMED,
 * returning smoothed normalized tilt offsets in [-1f, 1f] for 3D parallax layering.
 *
 * fix257: returns the offset as a [State] instead of a plain value.
 * Callers pass the State down WITHOUT reading it in composition, and
 * only the graphicsLayer blocks that draw the tilt read `.value` —
 * so a sensor tick invalidates those layers, not the whole
 * Home/Search/Browse composition and every card in it.
 */
@Composable
fun rememberGyroscopeParallaxOffset(): State<ParallaxOffset> {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current

  var targetX by remember { mutableFloatStateOf(0f) }
  var targetY by remember { mutableFloatStateOf(0f) }

  DisposableEffect(context, lifecycleOwner) {
    val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    val activeSensor = gyroSensor ?: accelSensor

    var integratedX = 0f
    var integratedY = 0f
    var lastTimestampNs = 0L

    val listener =
      object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
          when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
              if (lastTimestampNs != 0L) {
                val dt = (event.timestamp - lastTimestampNs) / 1_000_000_000f
                if (dt in 0f..0.2f) {
                  // Gentle spring-back decay so the card naturally re-centers over time
                  integratedX = ((integratedX + event.values[1] * dt * 1.6f) * 0.96f).coerceIn(-1f, 1f)
                  integratedY = ((integratedY + event.values[0] * dt * 1.6f) * 0.96f).coerceIn(-1f, 1f)
                  // fix258: publish on a 0.005 grid. A still phone
                  // still ticks the sensor ~16x/s and the decay
                  // above changed the float every tick, so the
                  // spring + every parallax graphicsLayer kept
                  // redrawing for an invisible move. Quantized,
                  // an unchanged value does not invalidate state
                  // at all; a real tilt crosses grid steps far
                  // faster than the eye can see the grid.
                  targetX = quantizeParallax(integratedX)
                  targetY = quantizeParallax(integratedY)
                }
              }
              lastTimestampNs = event.timestamp
            }
            Sensor.TYPE_ACCELEROMETER -> {
              // Normalized tilt fallback when hardware gyroscope is absent
              val normX = (-event.values[0] / 6.5f).coerceIn(-1f, 1f)
              val normY = ((event.values[1] - 4.5f) / 6.5f).coerceIn(-1f, 1f)
              // fix258: same 0.005 grid as the gyroscope path.
              targetX = quantizeParallax(targetX * 0.82f + normX * 0.18f)
              targetY = quantizeParallax(targetY * 0.82f + normY * 0.18f)
            }
          }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
      }

    fun register() {
      if (sensorManager != null && activeSensor != null) {
        lastTimestampNs = 0L
        sensorManager.registerListener(listener, activeSensor, SensorManager.SENSOR_DELAY_UI)
      }
    }

    fun unregister() {
      sensorManager?.unregisterListener(listener)
    }

    val lifecycleObserver = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> register()
        Lifecycle.Event.ON_PAUSE -> unregister()
        else -> Unit
      }
    }

    lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
      register()
    }

    onDispose {
      lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
      unregister()
    }
  }

  val smoothXState =
    animateFloatAsState(
      targetValue = targetX,
      animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow),
      label = "gyro_parallax_x",
    )
  val smoothYState =
    animateFloatAsState(
      targetValue = targetY,
      animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow),
      label = "gyro_parallax_y",
    )

  // Stable State identity across sensor ticks; the derived value is
  // only read inside graphicsLayer blocks (see above).
  return remember {
    derivedStateOf {
      ParallaxOffset(x = smoothXState.value, y = smoothYState.value)
    }
  }
}

/** fix258: snap a parallax offset to a 0.005 grid (see listener). */
private fun quantizeParallax(value: Float): Float = round(value * 200f) / 200f
