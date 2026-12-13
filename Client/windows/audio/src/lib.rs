use sonora::config::{AdaptiveDigital, EchoCanceller, GainController2};
use sonora::{AudioProcessing, Config, StreamConfig};
use std::ptr;

const SAMPLES: usize = 480;
const MAX_GAIN_DB: i32 = 50;

fn gain_controller(limit_db: i32) -> GainController2 {
    // Retain the limiter at zero. The adaptive stage must not start above
    // the selected ceiling, even during its initial convergence period.
    GainController2 {
        adaptive_digital: (limit_db > 0).then(|| {
            let base = AdaptiveDigital::default();
            AdaptiveDigital {
                max_gain_db: limit_db as f32,
                initial_gain_db: base.initial_gain_db.min(limit_db as f32),
                ..base
            }
        }),
        ..Default::default()
    }
}

fn processor() -> AudioProcessing {
    AudioProcessing::builder()
        .config(Config {
            echo_canceller: Some(EchoCanceller::default()),
            // GainController2::default() enables only its limiter. Keep
            // hardware input volume under the user's control, adapt in DSP.
            gain_controller2: Some(gain_controller(MAX_GAIN_DB)),
            // RNNoise runs after this stage. Do not stack another suppressor.
            noise_suppression: None,
            ..Default::default()
        })
        .render_config(StreamConfig::new(48000, 1))
        .capture_config(StreamConfig::new(48000, 1))
        .build()
}

#[unsafe(no_mangle)]
pub extern "C" fn chirp_aec_new() -> *mut AudioProcessing {
    std::panic::catch_unwind(|| Box::into_raw(Box::new(processor()))).unwrap_or(ptr::null_mut())
}

/// # Safety
/// The owner serializes this call with frame processing and destruction.
/// No input device restart or change of the AEC render path is necessary.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_aec_set_max_gain(
    state: *mut AudioProcessing,
    limit_db: i32,
) -> bool {
    if state.is_null() || !(0..=MAX_GAIN_DB).contains(&limit_db) {
        return false;
    }
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        let apm = &mut *state;
        let next = Some(gain_controller(limit_db));
        if apm.config().gain_controller2 != next {
            let mut config = apm.config().clone();
            config.gain_controller2 = next.clone();
            apm.apply_config(config);
        }
        apm.config().gain_controller2 == next
    }))
    .unwrap_or(false)
}

/// The capture callback owns this processor. The two input buffers and one
/// independent output buffer each hold exactly 10 ms of mono PCM at 48 kHz.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_aec_frame(
    state: *mut AudioProcessing,
    render: *const i16,
    microphone: *const i16,
    output: *mut i16,
    delay_ms: i32,
) -> bool {
    if state.is_null() || render.is_null() || microphone.is_null() || output.is_null() {
        return false;
    }
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        let apm = &mut *state;
        let render = std::slice::from_raw_parts(render, SAMPLES);
        let capture = std::slice::from_raw_parts(microphone, SAMPLES);
        let output = std::slice::from_raw_parts_mut(output, SAMPLES);
        apm.set_stream_delay_ms(delay_ms.clamp(0, 500)).is_ok()
            && apm.process_render_i16(render, &mut [0; SAMPLES]).is_ok()
            && apm.process_capture_i16(capture, output).is_ok()
    }))
    .unwrap_or(false)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_aec_free(state: *mut AudioProcessing) {
    if !state.is_null() {
        drop(unsafe { Box::from_raw(state) });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn energy(pcm: &[i16]) -> f64 {
        pcm.iter().map(|&v| f64::from(v).powi(2)).sum()
    }

    #[test]
    fn removes_delayed_speaker_echo() {
        // Six 10 ms blocks of acoustic delay with a weaker reflection.
        // The reference is deterministic and has no local speech mixed in.
        let mut seed = 47_u32;
        let mut history = [[0_i16; SAMPLES]; 8];
        let mut apm = processor();
        let mut input = 0.0;
        let mut output = 0.0;
        for i in 0..900 {
            let render: [i16; SAMPLES] = std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                ((seed >> 16) as i16) / 3
            });
            let mic: [i16; SAMPLES] =
                std::array::from_fn(|k| history[(i + 2) % 8][k] / 3 + history[(i + 1) % 8][k] / 9);
            history[i % 8] = render;
            let mut clean = [0; SAMPLES];
            assert!(unsafe {
                chirp_aec_frame(
                    &mut apm,
                    render.as_ptr(),
                    mic.as_ptr(),
                    clean.as_mut_ptr(),
                    60,
                )
            });
            if i >= 600 {
                input += energy(&mic);
                output += energy(&clean);
            }
        }
        let reduction = 10.0 * (input / output.max(1.0)).log10();
        eprintln!("synthetic echo reduction {reduction:.1} dB");
        assert!(reduction > 10.0, "delayed playback was not suppressed");
    }

    #[test]
    fn automatic_gain_changes_soft_near_end_audio() {
        // Hold the AEC configuration constant and compare against the same
        // processor with adaptive gain disabled, no speaker signal.
        let mut actual = processor();
        let mut fixed = processor();
        let mut config = fixed.config().clone();
        config.gain_controller2.as_mut().unwrap().adaptive_digital = None;
        fixed.apply_config(config);
        let mut powers = [0.0, 0.0];
        let mut phase: f64 = 0.0;
        let silence = [0; SAMPLES];
        for i in 0..180 {
            let mic: [i16; SAMPLES] = std::array::from_fn(|_| {
                phase += std::f64::consts::TAU * (155.0 + 22.0 * (i as f64 * 0.1).sin()) / 48000.0;
                (640.0 * phase.sin() + 410.0 * (phase * 2.0).sin() + 220.0 * (phase * 4.0).sin())
                    as i16
            });
            for (index, apm) in [&mut actual, &mut fixed].into_iter().enumerate() {
                let mut out = [0; SAMPLES];
                assert!(unsafe {
                    chirp_aec_frame(apm, silence.as_ptr(), mic.as_ptr(), out.as_mut_ptr(), 60)
                });
                if i >= 30 {
                    powers[index] += energy(&out);
                }
            }
        }
        let gain = 10.0 * (powers[0] / powers[1].max(1.0)).log10();
        eprintln!("soft near-end gain versus limiter only {gain:.1} dB");
        assert!(powers[1] > 0.0 && gain > 1.0);
        assert!(
            actual.config().noise_suppression.is_none(),
            "RNNoise owns noise suppression"
        );
    }

    #[test]
    fn processes_real_time_render_and_capture_frames() {
        let state = chirp_aec_new();
        assert!(!state.is_null());
        let mut result = [0; SAMPLES];
        let mut audible = false;
        for frame in 0..100 {
            let reference = [0; SAMPLES];
            let capture: [i16; SAMPLES] = std::array::from_fn(|i| {
                (5000.0 * (((i + frame * SAMPLES) as f64) * 0.07).sin()) as i16
            });
            assert!(unsafe {
                chirp_aec_frame(
                    state,
                    reference.as_ptr(),
                    capture.as_ptr(),
                    result.as_mut_ptr(),
                    60,
                )
            });
            audible |= result.iter().any(|v| v.unsigned_abs() > 250);
        }
        assert!(audible);
        unsafe { chirp_aec_free(state) };
    }
}
