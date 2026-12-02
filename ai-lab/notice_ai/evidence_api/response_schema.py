"""JSON Schema for the v1 additions. Existing v0 payload fields are preserved as additional properties."""


def schema():
    requiredness = {"type": "string", "enum": ["MANDATORY", "OPTIONAL", "CONDITIONAL", "UNKNOWN"]}
    condition = {"type": ["string", "null"]}
    item = {"type": "object", "required": ["requiredness", "requiredCondition"],
            "properties": {"requiredness": requiredness, "requiredCondition": condition},
            "allOf": [{"if": {"properties": {"requiredness": {"const": "CONDITIONAL"}}},
                       "then": {"properties": {"requiredCondition": {"type": "string", "minLength": 1}}}}]}
    comparison = {"type": ["object", "null"], "additionalProperties": False,
                  "required": ["subject", "operator", "target", "sourceQuote"],
                  "properties": {
                      "subject": {"enum": ["PERFORMANCE", "CERTIFICATION", "INDUSTRY_LICENSE", "REGION", "SANCTION", "OTHER"]},
                      "operator": {"enum": ["GTE", "LTE", "EQ", "IN", "EXISTS", "NOT_EXISTS", "BETWEEN", "GT", "LT"]},
                      "unit": {"enum": [None, "KRW", "COUNT", "YEAR", "PERSON"]},
                      "referenceTime": condition, "target": {"type": "string", "minLength": 1},
                      "sourceQuote": {"type": "string", "minLength": 1}}}
    node = {"type": "object", "properties": {"kind": {"enum": ["LOGICAL", "CONDITION"]}},
            "allOf": [{"if": {"properties": {"kind": {"const": "CONDITION"}}, "required": ["kind"]},
                       "then": {"required": ["comparison", "requiredValue"], "properties": {
                           "comparison": comparison, "requiredValue": {"type": ["number", "string", "array", "object", "null"]}}}}]}
    outcome = {"type": "object", "additionalProperties": False,
               "required": ["inputKey", "outcomeStatus", "outcomeComplete", "processedScope"],
               "properties": {"inputKey": {"type": "string", "minLength": 1},
                              "outcomeStatus": {"enum": ["PROCESSED", "PARTIAL", "NOT_PROCESSED"]},
                              "outcomeComplete": {"type": "boolean"}, "processedScope": {"type": "object"}},
               "allOf": [{"if": {"properties": {"outcomeStatus": {"const": "PROCESSED"}}},
                          "then": {"properties": {"outcomeComplete": {"const": True}}},
                          "else": {"properties": {"outcomeComplete": {"const": False}}}}]}
    return {"$schema": "https://json-schema.org/draft/2020-12/schema", "title": "postprocess/v1 response additions",
            "type": "object", "required": ["postprocessSchemaVersion", "responsePhase", "inputOutcomes", "items", "resultContentSha256"],
            "properties": {
                "postprocessSchemaVersion": {"const": "postprocess/v1"}, "responsePhase": {"enum": ["PREPARING", "FINAL"]},
                "resultId": {"type": "string", "format": "uuid"},
                "resultContentSha256": {"type": "string", "pattern": "^[0-9a-f]{64}$"},
                "inputOutcomes": {"type": "array", "minItems": 1, "items": outcome},
                "items": {"type": "array", "items": item},
                "evaluationPoints": {"type": ["array", "null"], "items": {"type": "object", "properties": {
                    "candidates": {"type": "array", "items": {"type": "object", "required": ["evaluationStage"],
                        "properties": {"evaluationStage": {"enum": ["TECHNICAL", "PRICE", None]}}}}}}},
                "eligibilityTree": {"type": ["object", "null"], "properties": {
                    "tree": {"type": ["object", "null"], "properties": {"nodes": {"type": "array", "items": node}}}}},
                "submissionDocuments": {"type": "object", "properties": {
                    "lists": {"type": ["array", "null"], "items": {"type": "object", "properties": {
                        "items": {"type": "array", "items": item}}}}}}},
            "allOf": [{"if": {"properties": {"responsePhase": {"const": "FINAL"}}},
                       "then": {"required": ["resultId"]}, "else": {"not": {"required": ["resultId"]}}}]}



def schema_v3():
    """The established response-additions schema, with major3 CONDITION projection."""
    import copy
    from .contract_v3 import CONDITION_SCHEMA
    result=schema()
    result['title']='postprocess/v3 response additions (source and decision checks separate)'
    result['properties']['postprocessSchemaVersion']={'const':'postprocess/v3'}
    node={'type':'object','allOf':[{'if':{'properties':{'kind':{'const':'CONDITION'}},'required':['kind']},
        'then':{'anyOf':[copy.deepcopy(CONDITION_SCHEMA),{'type':'object','required':['comparison','requiredValue'],
            'properties':{'comparison':{'type':'null'},'requiredValue':{'type':'null'}}}]}}]}
    result['properties']['eligibilityTree']['properties']['tree']['properties']['nodes']['items']=node
    return result
