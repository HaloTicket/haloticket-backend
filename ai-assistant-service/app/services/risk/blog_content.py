"""Read the fields of a submitted Blog revision without fetching links or media."""
import json
from dataclasses import dataclass
from datetime import datetime
from typing import Annotated

from pydantic import BaseModel, ConfigDict, Field, FiniteFloat, StringConstraints

MAX_DOCUMENT_BYTES = 256 * 1024
MAX_NODES = 4000
MAX_DEPTH = 10
MAX_URL_LENGTH = 2048

Identifier = Annotated[str, StringConstraints(min_length=1, max_length=64)]
Tag = Annotated[str, StringConstraints(min_length=1, max_length=200)]


class LinkedEvent(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: Identifier
    title: str | None = Field(default=None, min_length=1, max_length=300)
    startTime: datetime | None = None
    endTime: datetime | None = None
    locationName: str | None = Field(default=None, max_length=500)
    address: str | None = Field(default=None, max_length=1000)
    organizerName: str | None = Field(default=None, max_length=300)
    minPrice: FiniteFloat | None = Field(default=None, ge=0)


class BlogRevision(BaseModel):
    model_config = ConfigDict(extra="forbid")

    postId: Identifier
    revisionId: Identifier
    title: str = Field(min_length=1, max_length=200)
    excerpt: str | None = Field(default=None, max_length=500)
    content: dict | str | None = None
    tags: list[Tag] = Field(default_factory=list, max_length=10)
    events: list[LinkedEvent] = Field(default_factory=list, max_length=10)


@dataclass(frozen=True)
class Article:
    texts: dict[str, str]
    links: dict[str, str]


def extract(revision: BlogRevision) -> Article:
    """Join adjacent inline nodes and use line breaks at block boundaries."""
    texts = {"title": revision.title, "excerpt": revision.excerpt or "", "content": ""}
    texts.update({f"tags[{i}]": tag for i, tag in enumerate(revision.tags)})
    raw = revision.content
    if raw is None:
        return Article(texts, {})
    if isinstance(raw, str):
        # JSONB and clients can add formatting or Unicode escapes.
        if len(raw.encode("utf-8")) > 2 * MAX_DOCUMENT_BYTES:
            raise ValueError("document exceeds size limit")
        raw = json.loads(raw)
    if not isinstance(raw, dict) or raw.get("type") != "doc":
        raise ValueError("content must be a TipTap document")
    if len(json.dumps(raw, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > MAX_DOCUMENT_BYTES:
        raise ValueError("document exceeds size limit")

    pieces, links = [], {}
    count = 0

    def visit(node, depth: int) -> None:
        nonlocal count
        count += 1
        if count > MAX_NODES + 1 or depth > MAX_DEPTH:
            raise ValueError("document exceeds node or depth limit")
        if not isinstance(node, dict) or not isinstance(node.get("type"), str):
            raise ValueError("invalid TipTap node")
        kind = node["type"]
        if kind == "text":
            value = node.get("text")
            if not isinstance(value, str):
                raise ValueError("invalid TipTap text")
            pieces.append(value)
            marks = node.get("marks")
            if marks is None:
                marks = []
            if not isinstance(marks, list) or any(not isinstance(m, dict) for m in marks):
                raise ValueError("invalid TipTap marks")
            for mark in marks:
                if mark.get("type") == "link":
                    attrs = mark.get("attrs")
                    href = attrs.get("href") if isinstance(attrs, dict) else None
                    if not isinstance(href, str) or not 1 <= len(href) <= MAX_URL_LENGTH:
                        raise ValueError("invalid TipTap link")
                    links[f"content.link[{len(links)}]"] = href
            return
        if kind == "hardBreak":
            pieces.append("\n")
            return
        if kind == "image":
            attrs = node.get("attrs", {})
            if not isinstance(attrs, dict):
                raise ValueError("invalid TipTap image attributes")
            for key in ("alt", "caption"):
                if isinstance(attrs.get(key), str):
                    pieces.extend((attrs[key], "\n"))
        children = node.get("content")
        if children is None:
            children = []
        if not isinstance(children, list):
            raise ValueError("invalid TipTap children")
        for child in children:
            visit(child, depth + 1)
        if kind in {"paragraph", "heading", "listItem", "tableCell", "tableHeader"}:
            pieces.append("\n")

    visit(raw, 0)
    texts["content"] = "".join(pieces)
    return Article(texts, links)
