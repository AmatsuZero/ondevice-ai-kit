import json
import unittest
from pathlib import Path
import sys
import subprocess
from PIL import Image, ImageOps
from tempfile import TemporaryDirectory

class TestNaturalFrameAlpha(unittest.TestCase):
    def test_alpha_validation(self):
        with TemporaryDirectory() as tmpdir:
            refs = Path(tmpdir) / 'refs'
            refs.mkdir()
            capture = Path(tmpdir) / 'capture.png'

            img = Image.new('RGB', (1920, 1080), (128, 128, 128))
            img.paste((0, 0, 0), (960, 0, 1920, 1080))
            img.save(refs / '000.png')

            inverted = ImageOps.invert(img)
            inverted.save(refs / '001.png')

            test_cases = [
                ('plain_rgb', (0, 139), None, None),
                ('hidden', (0, 139), 0, 0),
                ('single_pixel', (0, 140), 254, 254),
                ('black_bar', (0, 139), 0, None)
            ]

            for label, where, alpha, expected_min in test_cases:
                cap = img.copy() if label == 'plain_rgb' else img.convert('RGBA')
                if label == 'hidden':
                    cap.putalpha(0)
                elif label in ('single_pixel', 'black_bar'):
                    rgb = img.getpixel(where)
                    cap.putpixel(where, (*rgb, alpha))

                cap.save(capture)

                output = Path(tmpdir) / (label + '.json')
                subprocess.run([
                    sys.executable,
                    str(Path(__file__).with_name('natural-frame-match.py').resolve()),
                    str(refs),
                    str(capture),
                    '0',
                    str(output)
                ], check=True)

                with open(output) as f:
                    result = json.load(f)

                if expected_min is None:
                    self.assertTrue(result['accepted'])
                    self.assertTrue(result['exact'])
                else:
                    self.assertFalse(result['accepted'])
                    self.assertEqual(result['reason'], 'non_opaque_video_roi')
                    self.assertEqual(result['min_alpha'], expected_min)
                    self.assertNotIn('psnr', result)


if __name__ == '__main__':
    unittest.main()
