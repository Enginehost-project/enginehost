"""Check the patch prompt and result resource wiring for English and debug en-XA."""

from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


APP_SOURCE = Path(__file__).resolve().parents[1] / "app" / "src"
PATCH_TOAST = "patch_installed_restarting"


class PatchCopyLocalizationTest(unittest.TestCase):
    def test_patch_install_toast_uses_a_resource(self):
        activity = APP_SOURCE / "main/kotlin/dev/enginehost/RuntimeActivity.kt"
        source = activity.read_text(encoding="utf-8")
        patch_result = source.split("override fun onActivityResult", 1)[1]
        patch_result = patch_result.split("startActivity(intent)", 1)[0]
        toast_messages = re.findall(
            r"Toast\.makeText\(\s*this\s*,\s*([^,]+),",
            patch_result,
        )
        self.assertEqual([f"R.string.{PATCH_TOAST}"], [text.strip() for text in toast_messages])

    def test_patch_install_toast_has_expanded_debug_pseudo_copy(self):
        default = self.read_copy("main/res/values/strings.xml")
        pseudo = self.read_copy("debug/res/values-en-rXA/strings.xml")
        self.assertEqual("Patch installed - restarting", default)
        self.assertTrue(pseudo.startswith("[") and pseudo.endswith("]"))
        self.assertGreater(len(pseudo), len(default))
        self.assertFalse(pseudo.isascii())

    def test_patch_prompt_uses_expanded_debug_pseudo_copy(self):
        activity = APP_SOURCE / "main/kotlin/dev/enginehost/RuntimeActivity.kt"
        source = activity.read_text(encoding="utf-8")
        prompt = source.split("private fun offerPatch(", 1)[1].split(".show()", 1)[0]
        for setter, name in (
            ("title", "patch_prompt_title"),
            ("message", "patch_prompt_message"),
            ("choice", "patch_prompt_choose_file"),
        ):
            with self.subTest(resource=name):
                self.assertIn(f".{setter}(getString(R.string.{name}))", prompt)
                default = self.read_copy("main/res/values/strings.xml", name)
                pseudo = self.read_copy("debug/res/values-en-rXA/strings.xml", name)
                self.assertTrue(pseudo.startswith("[") and pseudo.endswith("]"))
                self.assertGreater(len(pseudo), len(default))
                self.assertFalse(pseudo.isascii())

    def test_rejected_patch_uses_expanded_debug_pseudo_copy(self):
        activity = APP_SOURCE / "main/kotlin/dev/enginehost/RuntimeActivity.kt"
        source = activity.read_text(encoding="utf-8")
        name = "patch_install_rejected"
        self.assertRegex(
            source,
            r"if \(!installed\) \{\s*failAndFinish\(getString\(R\.string\."
            + name + r"\)\)\s*return",
        )
        default = self.read_copy("main/res/values/strings.xml", name)
        pseudo = self.read_copy("debug/res/values-en-rXA/strings.xml", name)
        self.assertEqual(
            "Couldn't use that file as a patch for this game", default.replace(r"\'", "'")
        )
        self.assertTrue(pseudo.startswith("[") and pseudo.endswith("]"))
        self.assertGreater(len(pseudo), len(default))
        self.assertFalse(pseudo.isascii())

    def read_copy(self, relative_path, name=PATCH_TOAST):
        root = ET.parse(APP_SOURCE / relative_path)
        matches = root.findall(f"./string[@name='{name}']")
        self.assertEqual(len(matches), 1)
        return matches[0].text
