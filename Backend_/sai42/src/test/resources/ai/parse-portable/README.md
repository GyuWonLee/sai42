# Portable parse fixtures

Synthetic responses from the local integration API with a parser double (task203), not real documents, OCR inference, SDK conversion or model calls. hwp-partial is an explicitly modified synthetic fixture with its own serviceJobId/aiJobId/parseResultId and parserVersion, sealed again using the actual Python identity/JCS helpers.

No SDK, license, private text, download URL or credentials. Java tests use these classpath fixtures and an owned loopback HTTP double. They run without a Python server or local result directory. Real Python API/SDK integration evidence remains a separate local validation record and is not claimed by these fixtures.
