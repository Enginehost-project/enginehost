"""Guard the Settings game browser folder rejection's localized copy."""

from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


APP_SOURCE = Path(__file__).resolve().parents[1] / "app" / "src"
MESSAGE = "browser_start_shared_storage_required"


class BrowserFolderCopyLocalizationTest(unittest.TestCase):
    def test_wrong_provider_uses_localized_copy(self):
        store = APP_SOURCE / "main/kotlin/dev/enginehost/GameBrowserStartStore.kt"
        self.assertRegex(
            store.read_text(encoding="utf-8"),
            r'require\(uri\.authority == "com\.android\.externalstorage\.documents"\)\s*'
            r'\{\s*resources\.getString\(R\.string\.' + re.escape(MESSAGE) + r'\)\s*\}',
        )

    def test_debug_pseudo_locale_expands_the_rejection(self):
        default = self.read_message("main/res/values")
        pseudo = self.read_message("debug/res/values-en-rXA")
        self.assertEqual("Choose a folder on internal or removable shared storage", default)
        self.assertTrue(pseudo.startswith("[") and pseudo.endswith("]"))
        self.assertGreater(len(pseudo), len(default))
        self.assertFalse(pseudo.isascii())

    def read_message(self, variant):
        root = ET.parse(APP_SOURCE / variant / "strings.xml")
        (entry,) = root.findall(f"./string[@name='{MESSAGE}']")
        return entry.text
