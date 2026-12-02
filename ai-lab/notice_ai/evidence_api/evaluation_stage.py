"""Explicit local score-label classification, only for postprocess/v1.

Do not infer from point values, task terminology, adjacent rows or a total.
Labels are produced by the existing source-only table parser, never model prose.
"""
import re

VERSION = "evaluation-stage-label-1"
LABELS = {
    "TECHNICAL": {"기술평가", "기술능력", "기술능력평가", "기술성평가", "기술제안서평가"},
    "PRICE": {"가격", "입찰가격", "가격평가", "입찰가격평가", "가격점수"},
}


def classify(label):
    normalized = re.sub(r"\s+", "", label or "")
    return next((stage for stage, labels in LABELS.items() if normalized in labels), None)


def enrich(body):
    body["versions"]["evaluationStageVersion"] = VERSION
    for table in body.get("evaluationPoints") or []:
        for candidate in table["candidates"]:
            candidate["evaluationStage"] = (None if candidate["role"] == "TOTAL"
                                            else classify(candidate.get("label")))


def spec():
    return {"version": VERSION, "path": "evaluationPoints[].candidates[].evaluationStage",
            "values": {"TECHNICAL": "기술", "PRICE": "가격"}, "nullable": True,
            "recognizedLabels": {key: sorted(value) for key, value in LABELS.items()},
            "nullWhen": ["명시적 라벨 없음", "기술·가격 혼합/합계", "지원 목록 밖 라벨"],
            "inheritFromParent": False, "recommendationWeightsApplied": False,
            "reviewRequired": True}
