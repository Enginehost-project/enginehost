"""Check the localized messages used by the runtime, update and report paths."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RESOURCES = ROOT / "app/src/main/res/values/strings.xml"


class RuntimeCopyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.strings = {element.attrib["name"]: element.text or ""
                       for element in ET.parse(RESOURCES).getroot().findall("string")}

    def test_unsupported_unity_copy_keeps_detected_version_and_machine_without_claiming_other_runtimes(self):
        for key, args in (("unhosted_unity", ["%1$s"]),
                          ("unhosted_unity_il2cpp", ["%1$s", "%2$s"]),
                          ("unhosted_unity_mono", ["%1$s", "%2$s"])):
            with self.subTest(key=key):
                text = self.strings[key]
                # The real UnhostedEngine passes version and detected architecture
                # when known; don't lose either when improving the wording.
                self.assertEqual(re.findall(r"%\d+\$s", text), args)
                self.assertIn("Enginehost", text)
                self.assertIn("core", text)
                self.assertNotIn("no Unity runtime exists for Android", text)
        self.assertIn("unknown", self.strings["unhosted_machine_pc"].lower())

    def test_update_copy_does_not_guess_connection_or_claim_installed_is_latest(self):
        self.assertIn("No newer", self.strings["app_update_none"])
        # AppUpdate fetch/decode, digest, storage and installer errors all
        # reach these existing messages. No cause is known to this copy.
        for key in ("app_update_check_failed", "app_update_failed"):
            with self.subTest(key=key):
                self.assertNotIn("connection", self.strings[key].lower())
                self.assertIn("again", self.strings[key].lower())

    def test_report_action_describes_opening_form_not_posting(self):
        self.assertIn("Open", self.strings["report_send"])
        self.assertIn("GitHub", self.strings["report_send"])
        self.assertIn("form", self.strings["report_send"].lower())
        self.assertIn("copi", self.strings["report_send_note"].lower())
        self.assertIn("account", self.strings["report_send_note"].lower())


if __name__ == "__main__":
    unittest.main()
