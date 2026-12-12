#!/usr/bin/env python3
"""Non-Gradle configuration/guard regression checks. Not an Android runtime substitute."""
from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET
import yaml

ROOT = Path(__file__).resolve().parents[1]


class LifecycleReleaseChecks(unittest.TestCase):
    def test_phone_allows_intentional_http_imports(self):
        manifest = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
        application = manifest.find('application')
        self.assertEqual('true', application.get('{http://schemas.android.com/apk/res/android}usesCleartextTraffic'))
        self.assertIsNone(application.get('{http://schemas.android.com/apk/res/android}networkSecurityConfig'))

    def test_release_builds_named_tag_and_validates_before_checkout(self):
        workflow = yaml.safe_load((ROOT / '.github/workflows/release.yml').read_text())
        steps = workflow['jobs']['release']['steps']
        self.assertEqual('Validate release tag', steps[0]['name'])
        self.assertEqual('refs/tags/${{ env.TAG }}', steps[1]['with']['ref'])
        # Execute the actual workflow validation shell, not a reimplemented regex.
        script = steps[0]['run']
        for tag in ['v1.24.2', 'v1.24.3-rc.1']:
            self.assertEqual(0, subprocess.run(['bash', '-c', script], env={'TAG': tag},
                                             capture_output=True).returncode)
        for tag in ['', 'main', '../v1.2.3', 'v1.2.3/../../other', 'v$(touch bad)', 'v1.2.3\nother']:
            self.assertNotEqual(0, subprocess.run(['bash', '-c', script], env={'TAG': tag},
                                                capture_output=True).returncode)

    def test_both_supported_old_device_builds_desugar_base64(self):
        for module in ['app', 'tv']:
            build = (ROOT / module / 'build.gradle.kts').read_text()
            resolver = (ROOT / module / 'src/main/java/com/deekshith/droidserve' /
                        ('tv/StreamResolver.kt' if module == 'tv' else 'StreamResolver.kt')).read_text()
            self.assertIn('java.util.Base64.getDecoder()', resolver)
            self.assertIn('isCoreLibraryDesugaringEnabled = true', build)
            self.assertIn('coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")', build)

    def test_duplicate_service_delivery_guard_precedes_promotion(self):
        source = (ROOT / 'app/src/main/java/com/deekshith/droidserve/HttpServer.kt').read_text()
        service = source.split('class ServerForegroundService : Service()', 1)[1]
        for branch in ['ACTION_START -> {', 'null -> {']:
            body = service.split(branch, 1)[1].split('startForegroundCompat', 1)[0]
            self.assertRegex(body, r'if \(startRequested\) return START_STICKY\s+startRequested = true')

    def test_receiver_denials_are_contained(self):
        source = (ROOT / 'app/src/main/java/com/deekshith/droidserve/BootReceiver.kt').read_text()
        self.assertIn('catch (e: IllegalStateException)', source)
        self.assertIn('catch (e: SecurityException)', source)
        self.assertLess(source.index('try {'), source.index('context.startForegroundService(start)'))

    def test_folder_picker_only_commits_after_grant_and_has_read_fallback(self):
        source = (ROOT / 'app/src/main/java/com/deekshith/droidserve/MainActivity.kt').read_text()
        self.assertRegex(source, r'if \(persistFolderPermission\(context, uri\)\) \{\s+selectedUri = uri')
        helper = source.split('internal fun persistFolderPermission', 1)[1].split('private fun saveUri', 1)[0]
        self.assertEqual(2, helper.count('catch (_: SecurityException)'))
        self.assertIn('takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)', helper)


if __name__ == '__main__':
    unittest.main(verbosity=2)
