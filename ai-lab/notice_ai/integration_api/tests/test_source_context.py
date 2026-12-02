"""Common format handoff: quotes stay exact, metadata survives prepare/postprocess. No SDK/model calls."""
import copy
import unittest

from notice_ai.integration_api.parsing.document import Coverage, build
from notice_ai.integration_api.projection import project_notice, postprocess_request, relink_evidence
from notice_ai.integration_api.source_context import build as context_build
from notice_ai.integration_api.source_context import validate
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.errors import ApiError
from notice_ai.evidence_api.prepare import stage1_request
from notice_ai.evidence_api import source
from notice_ai.prompts import profile
from notice_ai.util import sha256_json, sha256_text
from notice_ai.evidence_api.tests import fixtures as F


def document(fmt='HWPX', partial=False):
    ident='doc-'+fmt
    meta=dict(parse_result_id='prs-'+sha256_text(fmt)[:32], document_id=ident, content_version=1, document_domain='NOTICE',
              file_sha256='a'*64,declared=fmt,declared_normalized=fmt,detected=fmt,
              parser_version='synthetic',parser_libraries={},requested_outputs=['BLOCKS'])
    rows=[]
    texts=['모든 요건을 충족해야 함. 다만 예외 대상은 별도 확인.', '전체', '26년', '2.5년/ 11.80',
           '일부 과제는 연장, 표의 대상에만 적용. 기존 접수는 유효.']
    for i,text in enumerate(texts):
        loc={'page':1,'block':i,'bbox':[0,0,1,1]} if fmt=='PDF' else dict(section='Contents/section0.xml',paragraph=i+1,page=None,table=None,row=None,column=None)
        kind='PDF_BLOCK' if fmt=='PDF' else 'HWPX_PARAGRAPH'
        ann={}
        if fmt!='PDF' and i in (1,2,3):
            loc.update(table=1,row=0 if i<3 else 1,column=i-1 if i<3 else 0)
            ann={'table':dict(tableId=ident+'-table',row=loc['row'],column=loc['column'],rowSpan=1,columnSpan=2 if i==1 else 1)}
        rows.append(dict(blockId=ident+'-b'+str(i),documentId=ident,kind='TABLE_CELL' if ann else 'TEXT',
                         locationKind=kind,location=loc,text=text,annotation=ann))
    cov=Coverage();cov.ok('u1')
    if partial:cov.part('LARGE_IMAGE_NOT_READ','u1')
    warnings=[dict(code='PRIVATE_USE_CHARACTERS',units=['u1'],message='test warning')]
    return build(meta,rows,cov,warnings,text_source='HWPX_XML' if fmt!='PDF' else 'PDF_TEXT_LAYER')


def request(doc):
    return postprocess_request(project_notice('공고', [doc]),request_id='context-check')


def run(raw):
    return postprocess(PostprocessRequest.model_validate(raw),raw)


def rehash(packet):
    packet['contextSha256']=sha256_json({k:v for k,v in packet.items() if k!='contextSha256'})


class SourceContext(unittest.TestCase):
    def test_no_quote_or_location_rewrite(self):
        d=document();p=project_notice('공고',[d])
        self.assertEqual([(b['text'],b['location']) for b in p['blocks']],[(b['text'],b['location']) for b in d['blocks']])
        self.assertEqual(p['documents'][0]['rawBlocksSha256'],p['documents'][0]['projectedBlocksSha256'])
        self.assertEqual(p['sourceContext']['blocks'][d['blocks'][1]['blockId']]['table']['columnSpan'],2)

    def test_same_common_prepare_for_hwp_hwpx_docx_pdf(self):
        for fmt in ('HWP','HWPX','DOCX','PDF'):
            with self.subTest(fmt=fmt):
                raw=request(document(fmt));out=run(raw)
                self.assertEqual(out['sourceQuality']['documents'][0]['warnings'][0]['code'],'PRIVATE_USE_CHARACTERS')
                nxt=out['nextModelRequest']['request']
                self.assertIn('[source-context-1 DATA]',nxt['input'])
                self.assertIn('상위 제목',nxt['instructions'])
                self.assertIn('11.80',nxt['input'])

    def test_partial_and_complete_warning_are_not_equivalent_to_clean(self):
        for part in (True,False):
            out=run(request(document(partial=part)));row=out['sourceQuality']['documents'][0]
            self.assertEqual(row['coverage']['state'],'PARTIAL' if part else 'COMPLETE')
            self.assertTrue(row['warnings'])
            self.assertFalse(out['automaticEligibilityDecisionAllowed'])

    def test_legacy_without_context_keeps_exact_model_request(self):
        raw=request(document());raw.pop('sourceContext')
        req=PostprocessRequest.model_validate(raw);prof=profile('v2');src=source.build(req,prof)
        expected,sha=stage1_request(src['source_map'],prof)
        out=run(raw)
        self.assertNotIn('sourceQuality',out)
        self.assertEqual(out['nextModelRequest']['request'],expected)
        self.assertEqual(out['nextModelRequest']['requestSha256'],sha)

    def test_hash_tampering_rejected(self):
        raw=request(document());raw['sourceContext']['documents'][0]['warnings']=[]
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'SOURCE_CONTEXT_HASH_MISMATCH')

    def test_foreign_document_rejected_even_with_new_hash(self):
        raw=request(document());raw['sourceContext']['documents'][0]['documentId']='foreign';rehash(raw['sourceContext'])
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'SOURCE_CONTEXT_DOCUMENT_MISMATCH')

    def test_table_address_mismatch_rejected_even_with_new_hash(self):
        raw=request(document());table=next(iter(raw['sourceContext']['blocks'].values()))['table'];table['row']=99;rehash(raw['sourceContext'])
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'SOURCE_CONTEXT_TABLE_MISMATCH')

    def test_foreign_block_rejected(self):
        raw=request(document());raw['sourceContext']['blocks']['foreign']=next(iter(raw['sourceContext']['blocks'].values()));rehash(raw['sourceContext'])
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'SOURCE_CONTEXT_BLOCK_INVALID')

    def test_docx_list_marker_stays_metadata(self):
        d=document('DOCX');bid=d['blocks'][0]['blockId']
        d['extensions']['integration']['blocks'][bid]={'listMarker':dict(marker='1.',enumerated=True,inText=False,source='DOCLING_LIST_ITEM_MARKER')}
        raw=request(d);out=run(raw)
        self.assertEqual(raw['blocks'][0]['text'],d['blocks'][0]['text'])
        self.assertIn('"marker":"1."',out['nextModelRequest']['request']['input'])

    def test_context_is_bound_to_prepared_request_hash(self):
        raw=request(document());before=run(raw)['nextModelRequest']['requestSha256']
        raw['sourceContext']['documents'][0]['warnings']=[];rehash(raw['sourceContext'])
        raw['stages']['stage1']=F.responded({'items':[]},before)
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'MODEL_REQUEST_MISMATCH')

    def test_reference_only_context_requires_full_source_explicitly(self):
        raw=request(document());raw['sourceScope']='REFERENCED_ONLY'
        with self.assertRaises(ApiError) as ctx:run(raw)
        self.assertEqual(ctx.exception.code,'SOURCE_CONTEXT_REQUIRES_FULL')

    def test_stage2_and_relink_keep_context_without_changing_evidence(self):
        raw=request(document());prepared=run(raw)
        n=prepared['nextModelRequest']['promptUnits'][-1]['n']
        raw['stages']['stage1']=F.responded({'items':[['E',0,n]],'review':[]},prepared['nextModelRequest']['requestSha256'])
        out=run(raw)
        self.assertEqual(out['nextModelRequest']['stage'],'stage2')
        self.assertIn('selectedSourceBlocks',out['nextModelRequest']['request']['input'])
        linked=relink_evidence(out,[document()])
        self.assertTrue(linked)
        self.assertTrue(all(e['status']=='LINKED' for e in linked.values()))

    def test_no_text_document_context_supported(self):
        d=document();d['documentStatus']='NO_TEXT';d['blocks']=[];d['blocksSha256']=None
        d['coverage']=dict(state='NOT_PROCESSED',processedUnits=[],missingUnits=['u1'],reasons=[])
        out=run(request(d))
        self.assertEqual(out['sourceQuality']['documents'][0]['documentStatus'],'NO_TEXT')
        self.assertIsNone(out['nextModelRequest'])
