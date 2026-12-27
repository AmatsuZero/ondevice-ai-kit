import json
import unittest
from types import SimpleNamespace
from unittest import mock

from tools.probes import android_realtime_sr_device as probe
from tools.probes.android_realtime_sr_report import assess
from tools.tests.test_android_realtime_sr_report import make_index, make_run, latch


RUN_ID = '0123456789abcdef0123456789abcdef'
GENERATION = 7


def realistic_raw():
    run = {
        'schemaVersion': 1,
        'runId': RUN_ID,
        'fixtureSha256': probe.KNOWN_SHA,
        'generation': GENERATION,
        'loops': 1,
        'mode': 'ORIGINAL',
        'displayTimingSupported': False,
        'completed': True,
    }
    term = {
        'runId': RUN_ID,
        'case': 'original-egl',
        'status': 'completed',
        'detail': 'decode/audio complete',
        'frameCallbacks': 900,
        'lastAudioUs': 30_000_000,
        'presentationSupported': False,
        'swapBackends': {},
        'displayCount': 0,
    }
    rows = [
        {
            'runId': RUN_ID,
            'generation': GENERATION,
            'loop': 0,
            'sourceOrdinal': ordinal,
            'stage': 'decodeRelease',
            'ptsUs': ordinal * 1_000_000 // 30,
            'targetNs': ordinal * 1_000_000_000 // 30,
        }
        for ordinal in range(900)
    ]
    return term, run, ('\n'.join(json.dumps(row) for row in rows) + '\n').encode()


class ValidateDecodeTests(unittest.TestCase):

    def test_cmp_instrumentation_launch(self):
        self.assertEqual(
            probe.playback_instrumentation_args(
                "io.ondeviceai.demo.acceptance.test", RUN_ID, "original-egl"
            ),
            (
                "am", "instrument", "-e", "runId", RUN_ID, "-e", "srCase", "original-egl",
                "io.ondeviceai.demo.acceptance.test/io.ondeviceai.demo.PlaybackSessionInstrumentation",
            ),
        )
    def test_valid_realistic_raw(self):
        term, run, events = realistic_raw()
        self.assertIsNone(probe.validate_decode(term, run, events, RUN_ID, 'original-egl'))

    def test_sdk_timing_run_requires_requested_backend_and_pipeline(self):
        term, run, events = realistic_raw()
        term["case"] = "sdk-vulkan"
        run.update(mode="VULKAN", pipeline="sdk", requested="realtime.sr.vulkan.x2",
                   fixtureSha256=probe.KNOWN_540P_SHA)

        def check(overrides):
            return probe.validate_decode(term, {**run, **overrides}, events, RUN_ID,
                                         "sdk-vulkan", probe.KNOWN_540P_SHA)

        self.assertIsNone(check({}))
        self.assertIsNotNone(check({"pipeline": "legacy"}))
        self.assertIsNotNone(check({"mode": "SPATIAL"}))
        self.assertIsNotNone(check({"requested": None}))

    def test_original_ready_requires_early_submit_readiness(self):
        term, run, events = realistic_raw()
        term['case'] = 'original-ready'
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-ready')
        )

        run['earlySubmitReady'] = False
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-ready')
        )

        run['earlySubmitReady'] = True
        self.assertIsNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-ready')
        )

        term['case'] = 'original-egl'
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl')
        )

    def test_short_ready_expected_case_order(self):
        self.assertEqual(
            [launch for _, launch in probe.legs_for('short-ready')],
            [
                'original-ready',
                'spatial-ready',
                'spatial',
                'spatial-ready',
                'original-ready',
            ],
        )
        self.assertIn('spatial', probe.CASES)
        self.assertIn('spatial-ready', probe.CASES)

    def test_explicit_expected_sha_accepts_only_verified_fixture_profiles(self):
        term, run, events = realistic_raw()
        sha_540p = 'e698bee8c98c3158eb5e99e26f1cbe13334b52557720b2129a3e31dd2fa67dcb'
        run['fixtureSha256'] = sha_540p
        self.assertIsNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl', expected_sha=sha_540p)
        )

        run['fixtureSha256'] = probe.KNOWN_SHA
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl', expected_sha=sha_540p)
        )

        run['fixtureSha256'] = sha_540p
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl', expected_sha=probe.KNOWN_SHA)
        )

        unknown_sha = '0000000000000000000000000000000000000000000000000000000000000000'
        run['fixtureSha256'] = unknown_sha
        self.assertIsNotNone(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl', expected_sha=unknown_sha)
        )

    def test_rejects_wrong_pts(self):
        term, run, events = realistic_raw()
        rows = [json.loads(line) for line in events.splitlines()]
        rows[37]['ptsUs'] += 10
        events = ('\n'.join(json.dumps(row) for row in rows) + '\n').encode()
        self.assertIn('ptsUs', probe.validate_decode(term, run, events, RUN_ID, 'original-egl'))

    def test_rejects_bad_audio(self):
        term, run, events = realistic_raw()
        term['lastAudioUs'] = 28_000_000
        self.assertEqual(
            probe.validate_decode(term, run, events, RUN_ID, 'original-egl'),
            'invalid lastAudioUs',
        )

    def test_late_latch_remains_valid_with_forward_target_window(self):
        event = latch(0)
        event['latchBeginNs'] = event['targetNs'] + 1
        result = assess(make_index(1), make_run(), [event])
        self.assertEqual(result['counts']['unconfirmed'], 1)
        event['nextTargetNs'] = event['targetNs']
        with self.assertRaises(ValueError):
            assess(make_index(1), make_run(), [event])


class ValidateCmpApksTests(unittest.TestCase):
    APP = 'io.ondeviceai.demo.acceptance'
    GOOGLE_APP = APP + '.google'

    def run_validate(self, target, test, instrumentation_target, runner=None, **kw):
        manifests = {
            'target.apk': (target, None, None),
            'test.apk': (test, runner or probe.CMP_RUNNER, instrumentation_target),
        }

        def fake_cmd(argv, **_):
            kind, apk = argv[2], argv[3]
            package, runner_name, inst_target = manifests[apk]
            if kind == 'badging':
                text = "package: name='%s' versionCode='1'\n" % package
            else:
                text = (
                    'N: android=http://schemas.android.com/apk/res/android\n'
                    '  E: manifest (line=2)\n'
                    '    E: instrumentation (line=9)\n'
                    '      A: android:name(0x01010003)="%s" (Raw: "%s")\n'
                    '      A: android:targetPackage(0x01010021)="%s" (Raw: "%s")\n'
                    '    E: application (line=12)\n'
                ) % (runner_name, runner_name, inst_target, inst_target)
            return SimpleNamespace(stdout=text.encode(), returncode=0)

        with mock.patch.object(probe, 'cmd', fake_cmd):
            return probe.validate_cmp_apks('aapt', 'target.apk', 'test.apk', **kw)

    def test_correct_normal_and_google_pairs(self):
        self.assertEqual(
            self.run_validate(self.APP, self.APP + '.test', self.APP),
            {'target_package': self.APP, 'test_package': self.APP + '.test',
             'runner': probe.CMP_RUNNER, 'instrumentation_target': self.APP},
        )
        self.assertEqual(
            self.run_validate(self.GOOGLE_APP, self.GOOGLE_APP + '.test',
                              self.GOOGLE_APP, google=True),
            {'target_package': self.GOOGLE_APP, 'test_package': self.GOOGLE_APP + '.test',
             'runner': probe.CMP_RUNNER, 'instrumentation_target': self.GOOGLE_APP},
        )

    def test_rejects_wrong_swapped_and_mixed_pairs(self):
        app, google, test = self.APP, self.GOOGLE_APP, '.test'
        cases = [
            ('normal pair as google', (app, app + test, app), {'google': True}),
            ('google pair as normal', (google, google + test, google), {}),
            ('swapped target and test', (app + test, app, app), {}),
            ('swapped google target and test', (google + test, google, google), {'google': True}),
            ('normal app, google test', (app, google + test, app), {}),
            ('google app, normal test', (google, app + test, google), {'google': True}),
            ('normal mismatched target', (app, app + test, google), {}),
            ('google mismatched target', (google, google + test, app), {'google': True}),
            ('wrong runner', (app, app + test, app), {'runner': 'io.example.OtherRunner'}),
        ]
        for label, (target, test_id, inst_target), kw in cases:
            with self.subTest(label):
                with self.assertRaises(RuntimeError):
                    self.run_validate(target, test_id, inst_target, **kw)


if __name__ == '__main__':
    unittest.main()
