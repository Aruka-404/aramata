import tensorflow as tf

def test_tflite_gpu(model_path: str):
    try:
        # Load GPU delegate
        from tensorflow.lite.experimental import load_delegate
        gpu_delegate = load_delegate('libtensorflowlite_gpu_delegate.so')

        # Interpreter with GPU
        interpreter = tf.lite.Interpreter(
            model_path=model_path,
            experimental_delegates=[gpu_delegate]
        )
        interpreter.allocate_tensors()
        print("✅ GPU delegate loaded successfully!")

        # Get input/output details
        input_details = interpreter.get_input_details()
        output_details = interpreter.get_output_details()

        print("Input details:", input_details)
        print("Output details:", output_details)

        return True
    except Exception as e:
        print("❌ GPU delegate not available, falling back to CPU.")
        print("Error:", e)

        # Fallback CPU
        interpreter = tf.lite.Interpreter(model_path=model_path)
        interpreter.allocate_tensors()

        return False

if __name__ == "__main__":
    model_file = "model.tflite"  # ganti dengan path modelmu
    gpu_ok = test_tflite_gpu(model_file)

    if gpu_ok:
        print("Model is running on GPU 🚀")
    else:
        print("Model is running on CPU 🖥️")
