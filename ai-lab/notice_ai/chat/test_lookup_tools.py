import json
import unittest
from notice_ai.chat.engine import generate, Unsafe
from notice_ai.chat.test_chat import Fake

class LookupTools(unittest.TestCase):
    def test_three_topics_and_preparation_status_reach_provider(self):
        p=Fake({"text":"ok"})
        tools=[{"tool":"RECOMMENDATION_PREPARATION","topic":t,"status":"OK","hasMore":True,
                "items":[{"id":"notice-id","title":"public notice","preparationStatus":"STOPPED"}]}
               for t in ["RECOMMENDATIONS","SAVED_NOTICES","PREPARATIONS"]]
        generate(p,"q",[],[],"GENERAL",tools)
        self.assertEqual(json.loads(p.calls[0]["input"])["tools"],tools)
        self.assertIn("hasMore",p.calls[0]["instructions"])
    def test_invalid_topic_status_and_fields_never_reach_provider(self):
        cases=[{"topic":"SQL"},{"hasMore":"yes"},{"items":[{"id":"x","title":"ok","preparationStatus":"ELIGIBLE"}]},
               {"items":[{"id":"x","title":"ok","sql":"select"}]}]
        for change in cases:
            p=Fake({"text":"ok"});tool={"tool":"RECOMMENDATION_PREPARATION","status":"OK","items":[],**change}
            with self.assertRaises(Unsafe):generate(p,"q",[],[],"GENERAL",[tool])
            self.assertEqual(p.calls,[])
    def test_limit_four_tools(self):
        p=Fake({"text":"ok"});tool={"tool":"RECOMMENDATION_PREPARATION","status":"EMPTY","items":[]}
        with self.assertRaises(Unsafe):generate(p,"q",[],[],"GENERAL",[tool]*5)
        self.assertEqual(p.calls,[])
