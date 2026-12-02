"""Character-bigram BM25 over the request's own candidates. No index, no corpus statistics outside the request.

Same tokenisation and formula as the 096 contract example builder (bigrams of the whitespace-free text,
k1=1.2, b=0.75, idf = ln(1 + (N - df + 0.5) / (df + 0.5))), after NFC + whitespace collapse.
Scores are raw and request-relative: adding or removing a candidate changes every idf.
"""
import math
import re
import unicodedata
from collections import Counter

BM25_VERSION = "bm25-char-bigram-0.1"
K1, B = 1.2, 0.75


def normalize(text):
    return re.sub(r"\s+", " ", unicodedata.normalize("NFC", text)).strip()


def bigrams(text):
    t = re.sub(r"\s+", "", normalize(text))
    return [t[i:i + 2] for i in range(len(t) - 1)]


def scores(query, docs):
    toks = [bigrams(d) for d in docs]
    if not toks:
        return []
    avg = (sum(map(len, toks)) / len(toks)) or 1.0
    df = Counter(t for ts in toks for t in set(ts))
    n = len(docs)
    q = set(bigrams(query))
    out = []
    for ts in toks:
        tf = Counter(ts)
        s = 0.0
        for g in q:
            if g in tf:
                idf = math.log(1 + (n - df[g] + 0.5) / (df[g] + 0.5))
                s += idf * tf[g] * (K1 + 1) / (tf[g] + K1 * (1 - B + B * len(ts) / avg))
        out.append(round(s, 6))
    return out
