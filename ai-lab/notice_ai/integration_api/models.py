"""Typed schema of what the integrated parser adds, and the full check of a parse result.

The parse-local-0.1 ParsedDocument of task 100 is unchanged (same model, same field names): every integrated result
also validates as ``parse_api.models.ParsedDocument``. Additions are explicit, not ``extra='allow'``:
  * ``location`` is typed per ``locationKind`` (LOCATIONS below; HWPX gained row/column, DOCX kinds are new);
  * ``extensions.integration`` (IntegrationExtension): table cell structure, list markers, Docling references,
    character issues per block, coverage detail (unread vs partially read) and the criteria used;
  * optional OCR (task 117, off by default): OCR line locations (PDF_OCR_LINE / IMAGE_OCR_LINE, always
    ``source: "OCR"``), a per-block ``ocr`` annotation and ``extensions.integration.ocr``.
"""
from typing import Any, Dict, List, Literal, Optional

from pydantic import BaseModel, ConfigDict, Field, model_validator

from ..parse_api.models import Block, ParsedDocument, ParseResultEnvelope
from . import INTEGRATION_EXT_VERSION


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


# ---- locations ---------------------------------------------------------------------------------------------
class PdfBlockLocation(Strict):
    page: int = Field(ge=1)
    block: int = Field(ge=1)
    bbox: List[float] = Field(min_length=4, max_length=4)


class HwpxParagraphLocation(Strict):
    section: str
    paragraph: int = Field(ge=1)
    page: None
    table: Optional[int] = Field(ge=1)
    row: Optional[int] = Field(ge=0)
    column: Optional[int] = Field(ge=0)


class DocxParagraphLocation(Strict):
    paragraph: Optional[int] = Field(ge=1)
    table: None
    row: None
    column: None
    page: None


class DocxTableCellLocation(Strict):
    paragraph: None
    table: Optional[int] = Field(ge=1)
    row: int = Field(ge=0)
    column: int = Field(ge=0)
    page: None


class OcrLineLocation(Strict):
    page: int = Field(ge=1)
    line: int = Field(ge=1)
    bbox: List[float] = Field(min_length=4, max_length=4)
    bboxUnit: Literal["pt", "px"]
    origin: Literal["TOP_LEFT"]
    source: Literal["OCR"]


class PdfOcrLineLocation(OcrLineLocation):
    bboxUnit: Literal["pt"]


class ImageOcrLineLocation(OcrLineLocation):
    bboxUnit: Literal["px"]


LOCATIONS = {"PDF_BLOCK": PdfBlockLocation, "HWPX_PARAGRAPH": HwpxParagraphLocation,
             "DOCX_PARAGRAPH": DocxParagraphLocation, "DOCX_TABLE_CELL": DocxTableCellLocation,
             "PDF_OCR_LINE": PdfOcrLineLocation, "IMAGE_OCR_LINE": ImageOcrLineLocation}


class IntegratedBlock(Block):
    @model_validator(mode="after")
    def _location(self):
        model = LOCATIONS.get(self.locationKind)
        if model is None:
            raise ValueError(f"unknown locationKind {self.locationKind}")
        model.model_validate(self.location)
        cell = self.location.get("row") is not None
        if (self.kind == "TABLE_CELL") != cell:
            raise ValueError("kind TABLE_CELL <=> location.row/column set")
        return self


# ---- extensions.integration --------------------------------------------------------------------------------
class TableCell(Strict):
    tableId: str
    row: int = Field(ge=0)
    column: int = Field(ge=0)
    rowSpan: int = Field(ge=1)
    columnSpan: int = Field(ge=1)
    cellParagraph: Optional[int] = Field(default=None, ge=1, description="HWPX: n-th paragraph inside the cell")
    columnHeader: Optional[bool] = None
    rowHeader: Optional[bool] = None


class ListMarker(Strict):
    marker: str = Field(description="Docling's rendered list marker; '' for bullets")
    enumerated: bool
    inText: bool = Field(description="false: the marker is not in block text (Word auto numbering)")
    source: Literal["DOCLING_LIST_ITEM_MARKER"]


class DoclingRef(Strict):
    ref: str
    label: str
    contentLayer: Optional[str] = None
    cleanedText: Optional[str] = Field(default=None, description="Docling 'text' when it differs from block text (orig)")


class CharIssues(Strict):
    controlChars: Optional[int] = None
    replacementChars: Optional[int] = None
    privateUseChars: Optional[int] = None


class OcrLine(Strict):
    unit: str
    region: Optional[int] = None
    engineScore: Optional[float] = Field(description="엔진 출력값. 정확도·완독·판정 기준 아님")
    bboxPx: Optional[List[float]] = Field(default=None, min_length=4, max_length=4)
    reviewRequired: Literal[True]
    reviewReasons: List[str] = Field(min_length=1)


class BlockAnnotation(Strict):
    table: Optional[TableCell] = None
    listMarker: Optional[ListMarker] = None
    docling: Optional[DoclingRef] = None
    charIssues: Optional[CharIssues] = None
    ocr: Optional[OcrLine] = None


class ReasonUnits(Strict):
    code: str
    units: List[str]


class Criteria(Strict):
    imageAreaRatioPartial: float
    replacementCharsPartial: int
    note: str


class CoverageDetail(Strict):
    unread: List[ReasonUnits] = Field(description="units nothing was read from")
    partial: List[ReasonUnits] = Field(description="units read with content known to be incomplete")
    criteria: Criteria


class Normalization(Strict):
    normalizedText: str
    projectionText: str


class Characters(Strict):
    totals: Dict[str, int]
    byUnit: Dict[str, Dict[str, int]]


class OcrExtension(Strict):
    adapterVersion: str
    engine: Dict[str, Any] = Field(description="engineVersion, libraries, model files and SHA256, settings, state")
    run: Dict[str, Any]
    reviewRulesVersion: str
    reviewReasonCounts: Dict[str, int]
    coordinates: Dict[str, str]
    units: List[Dict[str, Any]]
    notes: List[str]


class IntegrationExtension(Strict):
    version: Literal["integration-ext-0.1"]
    textSource: Optional[Literal["PDF_TEXT_LAYER", "HWPX_XML", "DOCX_XML", "IMAGE_OCR"]]
    normalization: Normalization
    coverageDetail: CoverageDetail
    characters: Characters
    blocks: Dict[str, BlockAnnotation] = Field(description="blockId -> annotation; blocks without additions absent")
    parserConfig: Optional[Dict[str, Any]] = None
    ocr: Optional[OcrExtension] = None


class IntegratedExtensions(Strict):
    parseApi: Dict[str, Any] = Field(description="task 100 keys (format, processingUnits, segmentation, scan, ocr, ...)")
    integration: IntegrationExtension


class IntegratedParsedDocument(ParsedDocument):
    blocks: List[IntegratedBlock]
    extensions: IntegratedExtensions

    @model_validator(mode="after")
    def _cross(self):
        ids = {b.blockId for b in self.blocks}
        ann = self.extensions.integration.blocks
        stray = [k for k in ann if k not in ids]
        if stray:
            raise ValueError("annotation for unknown blockId")
        for b in self.blocks:
            if b.kind == "TABLE_CELL" and b.locationKind in ("HWPX_PARAGRAPH", "DOCX_TABLE_CELL"):
                t = ann.get(b.blockId) and ann[b.blockId].table
                if t is None or (t.row, t.column) != (b.location["row"], b.location["column"]):
                    raise ValueError("TABLE_CELL block without matching table annotation")
            is_ocr = b.location.get("source") == "OCR"
            if is_ocr != (b.locationKind in ("PDF_OCR_LINE", "IMAGE_OCR_LINE")):
                raise ValueError("location.source OCR <=> OCR locationKind")
            if is_ocr and not (ann.get(b.blockId) and ann[b.blockId].ocr):
                raise ValueError("OCR block without ocr annotation")
        return self


class IntegratedParseResultEnvelope(ParseResultEnvelope):
    parsedDocument: IntegratedParsedDocument


assert INTEGRATION_EXT_VERSION == "integration-ext-0.1"


def validate_document(doc):
    """Both checks: task 100's model (compatibility) and the integrated typed model. Raises pydantic errors."""
    ParsedDocument.model_validate(doc)
    IntegratedParsedDocument.model_validate(doc)
