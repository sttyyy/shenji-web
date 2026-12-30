"""Run a fixed, offline audit operation against staged copies."""

import base64
import csv
import io
import json
import math
import re
import shutil
import subprocess
import sys
from bisect import bisect_right
from collections import Counter, defaultdict
from pathlib import Path
from tempfile import TemporaryDirectory


def command(args, seconds):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, timeout=seconds).stdout


def artifact(name, content):
    if len(content) > 8 * 1024 * 1024:
        raise ValueError("派生文件超过 8 MiB")
    return {"name": name, "body": base64.b64encode(content).decode("ascii")}


def prepare_ocr(path, target):
    import numpy as np
    from PIL import Image

    with Image.open(path) as raw:
        if raw.width * raw.height > 16_000_000:
            raise ValueError("OCR 图片超过 1600 万像素，请缩小后重试")
        image = raw.convert("L")
    search = image.copy()
    search.thumbnail((720, 720))

    def strength(angle):
        pixels = np.asarray(search.rotate(angle, Image.Resampling.BILINEAR, fillcolor=255))
        counts = np.count_nonzero(pixels < 150, axis=1)
        return float(np.mean(counts.astype(float) ** 2))

    baseline = strength(0)
    angles = [step * 0.5 for step in range(-10, 11)]
    best = max(angles, key=lambda angle: (strength(angle), -abs(angle)))
    angle = best if strength(best) > baseline * 1.06 else 0.0
    straight = image.rotate(angle, Image.Resampling.BILINEAR, fillcolor=255) if angle else image
    pixels = np.array(straight)
    mask = pixels < 165

    def separators(counts, span):
        contiguous = []
        for index in np.flatnonzero(counts >= span * 0.52):
            position = int(index)
            if contiguous and position - contiguous[-1][-1] <= 2:
                contiguous[-1].append(position)
            else:
                contiguous.append([position])
        return [run for run in contiguous if len(run) <= 12]

    horizontal = separators(np.count_nonzero(mask, axis=1), straight.width)
    vertical = separators(np.count_nonzero(mask, axis=0), straight.height)
    if len(horizontal) >= 2:
        for run in horizontal:
            pixels[max(0, run[0] - 1):run[-1] + 2, :] = 255
    if len(vertical) >= 2:
        for run in vertical:
            pixels[:, max(0, run[0] - 1):run[-1] + 2] = 255
    Image.fromarray(pixels).save(target)
    return (angle, straight.width, straight.height,
            [run[len(run)//2] for run in horizontal] if len(horizontal) >= 2 else [],
            [run[len(run)//2] for run in vertical] if len(vertical) >= 2 else [])


def ocr_rectangle(left, top, right, bottom, angle, width, height):
    r = math.radians(angle)
    center_x, center_y = width / 2, height / 2
    points = []
    for x, y in ((left, top), (right, top), (right, bottom), (left, bottom)):
        dx, dy = x - center_x, y - center_y
        points.append((dx * math.cos(r) - dy * math.sin(r) + center_x,
                       dx * math.sin(r) + dy * math.cos(r) + center_y))
    x1, y1 = max(0, math.floor(min(p[0] for p in points))), max(0, math.floor(min(p[1] for p in points)))
    x2, y2 = min(width, math.ceil(max(p[0] for p in points))), min(height, math.ceil(max(p[1] for p in points)))
    return f"{x1},{y1},{max(0,x2-x1)},{max(0,y2-y1)}"


def ocr(files, options):
    rows = []
    pages_seen = 0
    language = "eng" if options.get("language") == "en" else "chi_sim+eng"
    for index, path in enumerate(files):
        pdf = path.suffix == ".pdf"
        page_count = 1
        if pdf:
            info = command(["pdfinfo", str(path)], 8).decode("utf-8", errors="replace")
            match = re.search(r"^Pages:\s+(\d+)", info, re.M)
            if not match:
                raise ValueError("无法读取 PDF 页数")
            page_count = int(match.group(1))
        pages_seen += page_count
        if pages_seen > 12:
            raise ValueError("OCR 每批最多 12 页，请分批上传")
        for page in range(1, page_count + 1):
            image = path
            if pdf:
                image = path.parent / f"ocr-{index}-{page}"
                command(["pdftoppm", "-f", str(page), "-l", str(page), "-singlefile",
                         "-r", "180", "-scale-to", "2000", "-png", str(path), str(image)], 12)
                image = image.with_suffix(".png")
            prepared = image.parent / f"straight-{index}-{page}.png"
            angle, width, height, horizontal, vertical = prepare_ocr(image, prepared)
            text = command(["tesseract", str(prepared), "stdout", "-l", language, "--psm", "6", "tsv"], 25)
            lines = defaultdict(list)
            for word in csv.DictReader(io.StringIO(text.decode("utf-8")), delimiter="\t"):
                if word.get("level") == "5" and (word.get("text") or "").strip():
                    lines[(word["block_num"], word["par_num"], word["line_num"])].append(word)
            if not lines:
                rows.append({"_source": index, "页码": page, "复核": "空白页或未识别到文字"})
            for words in lines.values():
                left, top = min(int(w["left"]) for w in words), min(int(w["top"]) for w in words)
                right = max(int(w["left"]) + int(w["width"]) for w in words)
                bottom = max(int(w["top"]) + int(w["height"]) for w in words)
                confidence = round(sum(float(w["conf"]) for w in words) / len(words), 1)
                content = " ".join(w["text"] for w in words)
                content = re.sub(r"(?<=[\u4e00-\u9fff]) (?=[\u4e00-\u9fff])", "", content)
                detail = {"_source": index, "页码": page, "文字": content[:1800], "置信度": confidence,
                          "复核": "待人工复核" if confidence < 75 else "", "纠斜（度）": angle,
                          "页内矩形（像素）": ocr_rectangle(left, top, right, bottom, angle, width, height)}
                word_boxes = []
                cells = defaultdict(list)
                for word in words:
                    x, y = int(word["left"]), int(word["top"])
                    w, h = int(word["width"]), int(word["height"])
                    box = ocr_rectangle(x, y, x+w, y+h, angle, width, height)
                    word_boxes.append(f'{word["text"]}@{box}')
                    if horizontal or vertical:
                        cells[(bisect_right(horizontal, y + h / 2) + 1,
                               bisect_right(vertical, x + w / 2) + 1)].append(word["text"])
                detail["词框"] = " | ".join(word_boxes)[:1800]
                if cells:
                    detail["分隔线区块"] = " | ".join(f'{row}.{col} ' + " ".join(values)
                                                     for (row, col), values in cells.items())[:1800]
                rows.append(detail)
            if len(rows) > 1_200:
                raise ValueError("OCR 底稿超过 1200 行，请分批")
    return {"summary": {"页数": pages_seen, "引擎": "Tesseract", "语言": language},
            "sections": {"OCR 页内证据": rows}}


def transcript(files, options):
    from vosk import KaldiRecognizer, Model, SetLogLevel

    SetLogLevel(-1)
    english = options.get("language") == "en"
    label = "en-us-0.15" if english else "cn-0.22"
    model = Model("/models/vosk-model-small-" + label)
    rows = []
    for index, path in enumerate(files):
        pcm = command(["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist",
                       "file,pipe", "-i", str(path), "-t", "181", "-ar", "16000", "-ac", "1",
                       "-f", "s16le", "pipe:1"], 25)
        if len(pcm) > 16000 * 2 * 180:
            raise ValueError("单段音频最多 180 秒，请分段")
        recognizer = KaldiRecognizer(model, 16000)
        recognizer.SetWords(True)
        chunks = []
        for offset in range(0, len(pcm), 8000):
            if recognizer.AcceptWaveform(pcm[offset:offset+8000]):
                chunks.append(json.loads(recognizer.Result()))
        chunks.append(json.loads(recognizer.FinalResult()))
        for chunk in chunks:
            words = chunk.get("result", [])
            if not words:
                continue
            rows.append({"_source": index, "起始秒": words[0]["start"], "结束秒": words[-1]["end"],
                         "转写": chunk["text"] if english else chunk["text"].replace(" ", ""),
                         "置信度": round(sum(w["conf"] for w in words) / len(words), 3)})
        if not any(row["_source"] == index for row in rows):
            rows.append({"_source": index, "转写": "未识别到可复核语句"})
    return {"summary": {"引擎": "Vosk " + label, "文件数": len(files)}, "sections": {"转写与时间定位": rows}}


def convert(files, options):
    rows, attachments = [], []
    for index, path in enumerate(files):
        command(["libreoffice", "-env:UserInstallation=file:///tmp/shenji-converter-profile",
                 "--headless", "--convert-to", "docx:Office Open XML Text", "--outdir",
                 str(path.parent), str(path)], 45)
        target = path.with_suffix(".docx")
        if not target.is_file():
            raise ValueError(f"第 {index + 1} 份文档无法转换。请确认是 Word DOC 或引擎支持的 WPS 文档")
        output = f"转换结果-{index + 1}.docx"
        attachments.append(artifact(output, target.read_bytes()))
        rows.append({"_source": index, "交付文件": output, "复核": "比对页眉、分页、字体和嵌入对象"})
    return {"summary": {"已转换": len(rows), "引擎": "LibreOffice Writer"},
            "sections": {"转换记录": rows}, "artifacts": attachments}


def drawing(files, options):
    import ezdxf
    from ezdxf import units
    from ezdxf.path import make_path

    drawing = ezdxf.readfile(files[0])
    selected = options.get("layer", "").casefold().strip()
    search = options.get("keyword", "").casefold().strip()
    unit = options.get("drawingUnit", "auto")
    factor = {"mm": 0.001, "cm": 0.01, "m": 1.0}.get(unit)
    if unit == "auto" and drawing.units not in (0, None):
        try:
            factor = units.conversion_factor(drawing.units, units.M)
        except (TypeError, ValueError):
            pass
    entities, texts, checks = [], [], []
    totals, counts, unsupported, duplicates = defaultdict(lambda: [0.0, 0.0]), Counter(), Counter(), set()
    if factor is None:
        checks.append({"线索": "单位缺失或不支持米制换算，请核实单位后重跑"})
    derived = 0

    def visit(entity, source, layer, depth):
        nonlocal derived
        derived += 1
        if depth > 9 or derived > 3500:
            raise ValueError("图纸块嵌套或待核实体超限，请缩小范围")
        layer = entity.dxf.layer if entity.dxf.layer != "0" else layer
        kind = entity.dxftype()
        if kind == "INSERT":
            layouts = entity.multi_insert() if entity.mcount > 1 else (entity,)
            for insert_index, entry in enumerate(layouts, 1):
                for index, child in enumerate(entry.virtual_entities(skipped_entity_callback=skip), 1):
                    visit(child, f"{source}/块{insert_index}.{index}", layer, depth + 1)
            return
        if selected and selected != layer.casefold():
            return
        counts[(layer, kind)] += 1
        location = {"_source": 0, "图层": layer, "实体定位": source, "类型": kind}
        if kind in ("TEXT", "MTEXT", "ATTRIB", "DIMENSION"):
            content = entity.plain_text() if kind == "MTEXT" else entity.dxf.get("text", "")
            if kind == "DIMENSION":
                measured = entity.get_measurement()
                location["实测（图纸单位）"] = round(measured, 6) if isinstance(measured, (int, float)) else str(measured)
                if content not in ("", "<>"):
                    checks.append({**location, "线索": "标注文字有手工指定值，请与图面实测对照"})
            if not search or search in content.casefold():
                texts.append({**location, "文字": content[:1600]})
            return
        if kind not in ("LINE", "ARC", "CIRCLE", "ELLIPSE", "SPLINE", "LWPOLYLINE", "POLYLINE"):
            unsupported[kind] += 1
            return
        try:
            path = make_path(entity)
            tolerance = 0.00025 / (factor or 1)
            vertices = []
            for vertex in path.flattening(tolerance, segments=12):
                if len(vertices) >= 25000:
                    raise ValueError("曲线细分过多，请拆分图纸")
                vertices.append(vertex)
            length = sum(a.distance(b) for a, b in zip(vertices, vertices[1:]))
            planar = not vertices or max(p.z for p in vertices) - min(p.z for p in vertices) <= tolerance
            area = (abs(sum(a.x*b.y - a.y*b.x for a, b in zip(vertices, vertices[1:]))) / 2
                    if path.is_closed and planar else 0.0)
            if kind == "CIRCLE" and planar:
                radius = entity.dxf.radius
                length, area = 2 * math.pi * radius, math.pi * radius * radius
            if not math.isfinite(length) or not math.isfinite(area):
                raise ValueError("图纸几何坐标超出有效范围")
            if len(vertices) <= 1000:
                coordinates = tuple(tuple(round(value, 6) for value in point) for point in vertices)
                signature = (layer, kind, min(coordinates, coordinates[::-1]))
                if signature in duplicates:
                    checks.append({**location, "线索": "图层内存在相同或反向实体"})
                duplicates.add(signature)
            if length == 0:
                checks.append({**location, "线索": "零长度实体"})
            if layer in drawing.layers and (drawing.layers.get(layer).is_off() or drawing.layers.get(layer).is_frozen()):
                checks.append({**location, "线索": "所在图层关闭或冻结，核对是否纳入清单"})
            quantities = {"长度（图纸单位）": round(length, 6), "面积（图纸单位²）": round(area, 6)}
            if factor is not None:
                quantities.update({"长度（m）": round(length * factor, 6), "面积（㎡）": round(area * factor * factor, 6)})
            totals[layer][0] += length
            totals[layer][1] += area
            entities.append({**location, **quantities})
        except TypeError:
            unsupported[kind] += 1

    def skip(entity, reason):
        unsupported[entity.dxftype()] += 1

    for entity in drawing.modelspace():
        visit(entity, entity.dxf.handle, entity.dxf.layer, 0)
    table = [{"图层": name, "长度": round(length*(factor or 1), 6), "面积": round(area*(factor or 1)**2, 6)}
             for name, (length, area) in sorted(totals.items())]
    if unsupported:
        checks.extend({"类型": name, "数量": count, "线索": "当前口径不计量，请人工判断"}
                      for name, count in sorted(unsupported.items()))
    return {"summary": {"DXF 版本": drawing.dxfversion, "图纸单位代码": drawing.units,
                        "输出单位": "m / ㎡" if factor is not None else "图纸单位 / 图纸单位²",
                        "长度和面积口径": "同层逐实体累加，闭合平面轮廓计面积，曲线按采样精度计算",
                        "已计量实体": len(entities)},
            "sections": {"图层汇总": table, "图层实体类型": [{"图层": layer, "类型": kind, "数量": count}
                         for (layer, kind), count in sorted(counts.items())],
                         "实体算量": entities, "文字和尺寸": texts, "图面核查": checks}}


def spatial(files, options):
    from pyproj import CRS, Transformer
    from shapely.geometry import mapping, shape
    from shapely.ops import transform
    from shapely.validation import explain_validity

    def crs(value):
        if not re.fullmatch(r"EPSG:\d{4,6}", str(value)):
            raise ValueError("坐标系应填写 EPSG 编码，例如 EPSG:4326 或 EPSG:32650")
        return CRS.from_user_input(value)

    def read(path, index, configured):
        document = json.loads(path.read_text("utf-8-sig"))
        source = crs(configured)
        if "crs" in document:
            raw = document["crs"].get("properties", {}).get("name", "")
            declared = re.search(r"EPSG(?::|::)(\d+)$", raw, re.I)
            if declared is None or crs("EPSG:" + declared.group(1)) != source:
                raise ValueError("文件声明坐标系与所选坐标系不一致")
        features = document.get("features")
        if document.get("type") != "FeatureCollection" or not isinstance(features, list) or len(features) > 250:
            raise ValueError("请选择最多 250 个要素的 GeoJSON FeatureCollection")
        entries = []
        for offset, feature in enumerate(features, 1):
            attrs = feature.get("properties") or {}
            name = attrs.get("layer", path.name)
            origin = {"_source": index, "图层": str(name)[:180], "要素 ID": str(feature.get("id", offset))[:180], "原始序号": offset}
            try:
                geometry = shape(feature.get("geometry"))
                if geometry.is_empty:
                    raise ValueError("空几何")
                if not geometry.is_valid:
                    raise ValueError(explain_validity(geometry))
                if source.is_geographic:
                    x1, y1, x2, y2 = geometry.bounds
                    if x1 < -180 or x2 > 180 or y1 < -90 or y2 > 90:
                        raise ValueError("经纬度越界")
                    if x2 - x1 > 180:
                        raise ValueError("跨日期变更线的要素须先拆分")
                entries.append((origin, geometry))
            except (ValueError, TypeError, AttributeError) as error:
                rejected.append({**origin, "原因": str(error)[:240]})
        return source, entries

    rejected = []
    source, a = read(files[0], 0, options.get("crs", "EPSG:4326"))
    if not a:
        return {"summary": {"有效要素": 0}, "sections": {"无效几何": rejected}}
    projection = source
    meter_axes = source.is_projected and all(info.unit_conversion_factor == 1 for info in source.axis_info[:2])
    if not meter_axes or source.to_epsg() == 3857:
        center = transform(Transformer.from_crs(source, 4326, always_xy=True).transform, a[0][1]).centroid
        projection = CRS.from_proj4(f"+proj=laea +lon_0={center.x} +lat_0={center.y} +datum=WGS84 +units=m")
    target_to_wgs84 = Transformer.from_crs(projection, 4326, always_xy=True)

    def project(dataset, source_crs):
        project_coordinates = Transformer.from_crs(source_crs, projection, always_xy=True)
        accepted = []
        for origin, geometry in dataset:
            projected = transform(project_coordinates.transform, geometry)
            quantities = (projected.area, projected.length, *projected.bounds)
            if not all(math.isfinite(quantity) for quantity in quantities) or not projected.is_valid:
                rejected.append({**origin, "原因": "投影后几何无效，请核对坐标系与精度"})
            else:
                accepted.append((origin, projected))
        return accepted

    a = project(a, source)
    b_crs, b = read(files[1], 1, options.get("overlayCrs") or options.get("crs", "EPSG:4326")) if len(files) == 2 else (source, [])
    b = project(b, b_crs)
    distance = float(options.get("bufferMeters") or 0)
    if not 0 <= distance <= 10000:
        raise ValueError("缓冲距离须为 0 至 10000 米")
    features, areas, intersections = [], [], []
    for origin, geometry in a:
        effective = geometry.buffer(distance) if distance else geometry
        areas.append({**origin, "面积（㎡）": round(geometry.area, 4), "边界或长度（m）": round(geometry.length, 4),
                      "缓冲后面积（㎡）": round(effective.area, 4)})
        display = transform(target_to_wgs84.transform, effective)
        features.append({"type": "Feature", "geometry": mapping(display),
                         "properties": {k: v for k, v in origin.items() if k != "_source"}})
        for other, other_geometry in b:
            if not effective.intersects(other_geometry):
                continue
            intersection = effective.intersection(other_geometry)
            intersections.append({**origin, "叠加层": other["图层"], "叠加要素 ID": other["要素 ID"],
                                  "叠加原始序号": other["原始序号"], "_overlay": 1, "面积（㎡）": round(intersection.area, 4),
                                  "关系": "边界接触" if effective.touches(other_geometry) else "相交"})
            if len(intersections) > 2000:
                raise ValueError("交叠结果超过 2000 行，请先分区")
    geojson = json.dumps({"type": "FeatureCollection", "features": features}, ensure_ascii=False,
                         allow_nan=False, separators=(",", ":")).encode()
    return {"summary": {"坐标系": source.to_string(), "测量坐标系": projection.name if not meter_axes else projection.to_string(),
                        "面积单位": "㎡", "无效要素": len(rejected)},
            "sections": {"要素测量": areas, "叠加与边界": intersections, "无效几何": rejected},
            "artifacts": [artifact("要素预览.geojson", geojson)]}


OPERATIONS = {"ocr": ocr, "transcribe": transcript, "doc-convert": convert, "drawing": drawing, "gis": spatial}


def main():
    job = json.load(sys.stdin)
    if job["operation"] == "health":
        import PIL
        import ezdxf
        import pyproj
        import shapely
        import vosk
        binaries = ("tesseract", "pdftoppm", "pdfinfo", "ffmpeg", "libreoffice")
        models = ("vosk-model-small-en-us-0.15", "vosk-model-small-cn-0.22")
        if not all(shutil.which(binary) for binary in binaries) or not all((Path("/models") / name).is_dir() for name in models):
            raise ValueError("专项镜像缺少 OCR、转写或文档转换依赖")
        return {"summary": {"Worker": "shenji-specialist@1"}}
    with TemporaryDirectory(prefix="audit-") as directory:
        files = []
        for index, value in enumerate(job["files"]):
            suffix = Path(value["name"]).suffix.lower()
            if not re.fullmatch(r"\.[a-z0-9]{1,12}", suffix):
                raise ValueError("无法识别资料扩展名")
            target = Path(directory) / f"source-{index + 1}{suffix}"
            target.write_bytes(base64.b64decode(value["body"], validate=True))
            files.append(target)
        return OPERATIONS[job["operation"]](files, job.get("parameters") or {})


if __name__ == "__main__":
    try:
        print(json.dumps(main(), ensure_ascii=False, allow_nan=False))
    except ValueError as failure:
        print(json.dumps({"error": str(failure)[:250]}, ensure_ascii=False))
    except subprocess.TimeoutExpired:
        print('{"error":"专项计算超过时限，请分批或缩小资料范围"}')
    except Exception:
        print('{"error":"专项引擎无法处理所选资料，请核对文件格式、密码和完整性"}')
