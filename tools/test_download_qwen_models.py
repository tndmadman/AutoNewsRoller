import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import download_qwen_models as models

class DownloadTests(unittest.TestCase):
    def test_privilege_fallback_and_reuse(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(models, 'LOCAL', Path(tmp)):
            calls = []
            model = models.MODEL_IDS[-1]
            def download(**kwargs):
                calls.append(kwargs)
                if 'local_dir' not in kwargs:
                    err = OSError('privilege denied')
                    err.winerror = 1314
                    raise err
                p = Path(kwargs['local_dir'])
                (p / 'config.json').write_text('{}')
                (p / 'model.safetensors').write_bytes(b'test')
                return str(p)
            result = models.download_model(model, download)
            self.assertEqual(result, models.model_source(model))
            self.assertEqual(len(calls), 2)
            self.assertEqual(models.download_model(model, download), result)
            self.assertEqual(len(calls), 2)
    def test_unrelated_failure_propagates(self):
        def download(**kwargs):
            raise OSError('disk error')
        with self.assertRaises(OSError):
            models.download_model(models.MODEL_IDS[0], download)

if __name__ == '__main__':
    unittest.main()
