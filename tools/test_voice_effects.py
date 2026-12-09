import unittest
import numpy as np
from voice_effects import process, PRESETS

class EffectsTest(unittest.TestCase):
    def test_shape_finite_and_deterministic(self):
        sr=24000
        t=np.arange(sr)/sr
        x=.3*np.sin(2*np.pi*112*t)+.1*np.sin(2*np.pi*700*t)
        for preset in PRESETS:
            for amount in (25,75,100):
                y=process(x,sr,preset,amount)
                self.assertEqual(y.shape,x.shape)
                self.assertTrue(np.isfinite(y).all())
                self.assertLessEqual(np.max(np.abs(y)),.921)
                np.testing.assert_array_equal(y,process(x,sr,preset,amount))
                self.assertFalse(np.allclose(y,x))
        np.testing.assert_array_equal(process(x,sr,"masked",0),x)
        np.testing.assert_array_equal(process(x,sr,"none",75),x)
        np.testing.assert_array_equal(process(x,sr,"cinematic",75),process(x,sr,"masked",75))
    def test_stereo_and_silence(self):
        x=np.zeros((24000,2))
        np.testing.assert_array_equal(process(x,24000,"masked",75),x)
        x[50:100,0]=.2
        self.assertEqual(process(x,24000,"masked",75).shape,x.shape)
if __name__=="__main__":unittest.main()
