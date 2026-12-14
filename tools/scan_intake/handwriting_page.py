"""Find candidate lines on a single-column handwritten page for human review."""

import math

from PIL import Image


def selected_region_lines(image, selected_regions):
    """Yield line candidates in each selected region's order, with source coordinates."""
    if len(selected_regions) > 8:
        raise ValueError("한 페이지에서 최대 8개 영역을 선택하세요.")
    rectangles = []
    for x, y, width, height in selected_regions:
        right, bottom = x + width, y + height
        if (min(x, y) < 0 or min(width, height) < 120
                or right > image.width or bottom > image.height):
            raise ValueError("페이지 안에서 가로·세로 120픽셀 이상의 영역을 선택하세요.")
        if any(x < r and left < right and y < b and top < bottom
               for left, top, r, b in rectangles):
            raise ValueError("같은 줄을 중복 후보로 만들지 않도록 겹치지 않는 영역을 선택하세요.")
        rectangles.append((x, y, right, bottom))
    for selected, rectangle in zip(selected_regions, rectangles, strict=True):
        x, y, _, _ = selected
        candidates = page_lines(image.crop(rectangle))
        if not candidates:
            yield None, None, 0, selected
        for (left, top, width, height), crop, angle in candidates:
            yield [x + left, y + top, width, height], crop, angle, selected


def page_lines(image):
    import numpy as np

    gray = image.convert("L")
    width, height = gray.size
    if min(width, height) < 120:
        return []
    thumb = gray.resize((width // 3, height // 3))
    scores = []
    for angle in range(-6, 7):
        trial = np.asarray(thumb.rotate(angle / 2, fillcolor=255), dtype=np.int16)
        contrast = np.maximum(0, np.int16(np.percentile(trial, 60)) - trial)
        counts = contrast.sum(axis=1, dtype=np.float64)
        scores.append((np.square(counts).sum(), -abs(angle), angle))
    angle = max(scores)[2] / 2
    leveled = gray.rotate(angle, resample=Image.Resampling.BICUBIC, fillcolor=255)
    raster = np.asarray(leveled).copy()
    paper = np.percentile(raster, 65)
    ink = raster < paper - 25
    rules = ink.sum(axis=1) > width * .68
    ink[rules] = False
    raster[rules] = int(paper)
    counts = ink.sum(axis=1)
    active = np.flatnonzero(counts >= max(3, np.percentile(counts, 97) * .065))
    if active.size == 0:
        return []
    scale = max(.55, min(1.6, min(width, height) / 1400))
    bands = np.split(active, np.flatnonzero(np.diff(active) > round(14 * scale)) + 1)
    if len(bands) > 60:
        return []
    prepared = Image.fromarray(raster)
    lines = []
    for band in bands:
        top, bottom = int(band[0]), int(band[-1]) + 1
        if bottom - top > 104 * scale:
            return []
        if bottom - top < 16 * scale:
            continue
        columns = np.flatnonzero(ink[top:bottom].sum(axis=0) >= 2)
        if columns.size < 12:
            continue
        box = (max(0, int(columns[0]) - 18), max(0, top - 12),
               min(width, int(columns[-1]) + 19), min(height, bottom + 12))
        bounds = source_bounds(box, angle, width, height)
        if min(bounds[2:]) <= 0:
            return []
        lines.append((bounds, prepared.crop(box), angle))
    return lines


def source_bounds(box, angle, width, height):
    """Map the corners of a leveled crop back to the upright source page."""
    left, top, right, bottom = box
    center_x, center_y = width / 2, height / 2
    cosine, sine = math.cos(math.radians(angle)), math.sin(math.radians(angle))
    corners = [
        (center_x + cosine * (x - center_x) - sine * (y - center_y),
         center_y + sine * (x - center_x) + cosine * (y - center_y))
        for x in (left, right) for y in (top, bottom)
    ]
    xs, ys = zip(*corners, strict=True)
    x0, y0 = max(0, math.floor(min(xs))), max(0, math.floor(min(ys)))
    x1, y1 = min(width, math.ceil(max(xs))), min(height, math.ceil(max(ys)))
    return [x0, y0, x1 - x0, y1 - y0]
