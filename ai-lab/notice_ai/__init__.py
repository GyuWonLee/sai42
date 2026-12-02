"""Notice structuring CLI: CPU parsing/restoration + cost-bounded gpt-6.1-sol extraction."""

PIPELINE_VERSION = "notice-ai-0.4.0"  # 0.4.0: service hooks (cache/ledger roots, stage progress), API package
SCHEMA_VERSION = "notice-structure-0.1"
MODEL = "gpt-6.1-sol"
ENDPOINT = "https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses"

# User-provided GMS rates (credits per token). Dashboard deduction is not verified.
INPUT_RATE = 0.02
OUTPUT_RATE = 0.1
