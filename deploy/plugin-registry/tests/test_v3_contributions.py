"""Exercise v3 declaration rules with an isolated registry fixture."""

from copy import deepcopy
import json
import unittest

from test_registry_tool import V3_CONTRIBUTIONS, registry_tool


class V3ContributionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.contributions = json.loads(V3_CONTRIBUTIONS.read_text(encoding="utf-8"))
        self.capabilities = {"STORAGE"}

    def test_accepts_manifest_and_optional_fields(self) -> None:
        registry_tool.validate_contributions(self.contributions, 3, self.capabilities)
        checklist = self.contributions[0]
        del checklist["deleteEvent"]
        checklist["badge"] = None
        self.contributions.append({"id": "counter", "kind": "Badge", "slot": "today.section", "text": "0/0"})
        registry_tool.validate_contributions(self.contributions, 3, self.capabilities)

    def test_v2_cannot_claim_new_slots(self) -> None:
        with self.assertRaisesRegex(registry_tool.RegistryValidationError, "requires? contractVersion 3"):
            registry_tool.validate_contributions(self.contributions, 2, set())

    def test_rejects_malformed_v3_contributions(self) -> None:
        row = {"id": "1", "text": "阅读", "checked": True}
        attacks = (
            (0, {"slot": "assistant.tool"}, "Checklist slot"),
            (0, {"shapeVersion": True}, "shapeVersion"),
            (0, {"badge": {"text": "数量", "tone": []}}, "Badge tone"),
            (0, {"items": [row, row]}, "Duplicate Checklist row"),
            (0, {"items": [dict(row, checked=1)]}, "checked must be boolean"),
            (0, {"items": [dict(row, actionPayload={})]}, "actionPayload"),
            (0, {"allowAdd": "true"}, "allowAdd"),
            (0, {"items": [{"id": "1", "text": "start\u0000end", "checked": False}]}, "Control characters"),
            (1, {"submitEvent": ""}, "submitEvent"),
            (2, {"notes": [{"id": "1", "text": "便签", "pinned": "true"}]}, "pinned must be boolean"),
            (2, {"notes": [{"id": "1", "text": "便签", "meta": []}]}, "meta"),
            (3, {"kind": "QuickCapture"}, "QuickCapture slot"),
            (3, {"description": None}, "description"),
            (3, {"hints": ["记便签", {"invalid": 1}]}, "hint"),
            (3, {"kind": ["AssistantTool"]}, "requires an AssistantTool"),
        )
        for index, alterations, error in attacks:
            with self.subTest(index=index, alterations=alterations):
                modified = deepcopy(self.contributions)
                modified[index].update(alterations)
                with self.assertRaisesRegex(registry_tool.RegistryValidationError, error):
                    registry_tool.validate_contributions(modified, 3, self.capabilities)
