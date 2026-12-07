import csv
import io
import os
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont
from docx import Document
from docx.enum.table import WD_TABLE_ALIGNMENT, WD_ALIGN_VERTICAL
from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.oxml import OxmlElement, parse_xml
from docx.oxml.ns import nsdecls, qn
from docx.shared import Inches, Pt, RGBColor
from reportlab.lib import colors
from reportlab.lib.enums import TA_JUSTIFY, TA_LEFT
from reportlab.lib.pagesizes import letter
from reportlab.lib.styles import getSampleStyleSheet, ParagraphStyle
from reportlab.lib.units import inch
from reportlab.platypus import (
    SimpleDocTemplate, Paragraph, Spacer, Table, TableStyle, Image as RLImage, Preformatted, PageBreak, KeepTogether
)

ROOT = Path(__file__).resolve().parents[2]
SPE_DIR = ROOT / "paper" / "wiley_spe"
FIG_DIR = SPE_DIR / "figures"
BENCH_DIR = ROOT / "docs" / "benchmarks"
SCREEN_DIR = ROOT / "docs" / "screenshots"

SPE_DIR.mkdir(parents=True, exist_ok=True)
FIG_DIR.mkdir(parents=True, exist_ok=True)


def load_font(name: str, size: int):
    win_fonts = Path("C:/Windows/Fonts")
    candidates = {
        "bold": [win_fonts / "arialbd.ttf", win_fonts / "segoeuib.ttf"],
        "reg": [win_fonts / "arial.ttf", win_fonts / "segoeui.ttf"],
        "mono": [win_fonts / "consola.ttf", win_fonts / "cour.ttf"],
    }
    for p in candidates.get(name, []):
        if p.exists():
            return ImageFont.truetype(str(p), size)
    return ImageFont.load_default()


def generate_figures():
    # Load observed CSV data
    spe_rows = []
    with open(BENCH_DIR / "spe_evaluation.csv", newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            spe_rows.append(row)

    sim_rows = []
    with open(BENCH_DIR / "metrics.csv", newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            sim_rows.append(row)

    f_title = load_font("bold", 44)
    f_sub = load_font("reg", 28)
    f_bold = load_font("bold", 30)
    f_reg = load_font("reg", 26)
    f_small = load_font("reg", 22)

    # ------------------------------------------------------------------
    # Figure 1: System Architecture Diagram (2400 x 1350 -> 600 DPI 4in wide)
    # ------------------------------------------------------------------
    w1, h1 = 2400, 1380
    img1 = Image.new("RGB", (w1, h1), "#FFFFFF")
    d1 = ImageDraw.Draw(img1)

    d1.text((80, 50), "Unbox Modular Architecture (Zero Shared Daemon)", fill="#1E222B", font=f_title)
    d1.text((80, 108), "Compile-time shared engine (unbox-core) inside independent CLI and Desktop deliverables", fill="#5D6678", font=f_sub)

    def box(x, y, bw, bh, title, lines, border="#8C96AA", fill="#F6F7FA", title_color="#1E222B"):
        d1.rounded_rectangle([x, y, x + bw, y + bh], radius=24, fill=fill, outline=border, width=5)
        d1.text((x + 28, y + 22), title, fill=title_color, font=f_bold)
        cy = y + 70
        for ln in lines:
            d1.text((x + 28, cy), ln, fill="#333B4A", font=f_small)
            cy += 36

    # Top independent deliverables
    box(80, 190, 1020, 260,
        "1. unbox-cli (Standalone Console Binary)",
        ["• Picocli subcommands: get, unpack, list, check",
         "• Instant startup (< 0.2s), zero background daemon",
         "• TerminalProgressRenderer (MB/s + Mbps + space saved)"],
        border="#1E222B", fill="#F8FAFC")

    box(1300, 190, 1020, 260,
        "2. unbox-desktop (Standalone GUI Binary)",
        ["• Embedded Spring Boot Virtual-Thread job queue",
         "• Swing + FlatLaf UI (Eosine Pink & Neutral Gray)",
         "• Remote EntryPickerDialog, Pause/Resume/Cancel, Safe Exit"],
        border="#D96B8C", fill="#FDF4F7", title_color="#A8385C")

    # Arrows down to core
    for cx in [590, 1810]:
        d1.line([cx, 450, cx, 535], fill="#1E222B", width=6)
        d1.polygon([(cx - 16, 520), (cx + 16, 520), (cx, 550)], fill="#1E222B")

    # Core box
    d1.rounded_rectangle([80, 555, 2320, 1040], radius=28, fill="#F4F6FA", outline="#1E222B", width=6)
    d1.text((115, 580), "unbox-core (Shared Java 21 Engine Library)", fill="#1E222B", font=f_bold)

    box(120, 645, 680, 355,
        "Network Stream Pipeline",
        ["• HttpRangeClient (HEAD + 1B probe)",
         "• Exponential-backoff HTTP retry",
         "• 256 KB LRU SeekableByteChannel",
         "• Single-pass ZIP Central Dir index",
         "• 16 MB parallel STORED chunking"],
        border="#4A5568", fill="#FFFFFF")

    box(860, 645, 680, 355,
        "Local In-Place Shrink Engine",
        ["• PreflightAnalyzer (free + FS check)",
         "• ZIP reverse tail truncation",
         "• NTFS FSCTL_SET_ZERO_DATA",
         "• Linux fallocate(PUNCH_HOLE)",
         "• Split .001 / .partN.rar cleanup"],
        border="#4A5568", fill="#FFFFFF")

    box(1600, 645, 680, 355,
        "Safety & Integrity Layer",
        ["• ZipSlip path-traversal sanitizer",
         "• .unbox-part atomic file staging",
         "• Streaming CRC32 verification",
         "• Atomic .unbox-journal checkpoints",
         "• Chunk-level resume on dropout"],
        border="#D96B8C", fill="#FFFFFF", title_color="#A8385C")

    # Bottom targets
    for cx in [460, 1200, 1940]:
        d1.line([cx, 1040, cx, 1110], fill="#1E222B", width=6)
        d1.polygon([(cx - 16, 1095), (cx + 16, 1095), (cx, 1125)], fill="#1E222B")

    box(120, 1130, 680, 180,
        "Remote HTTP/2 Server / CDN",
        ["RFC 9110 Range: bytes=...", "206 Partial Content / Stream"],
        border="#8C96AA", fill="#FFFFFF")
    box(860, 1130, 680, 180,
        "Local NTFS / ReFS / ext4 Storage",
        ["Physical cluster deallocation", "Zero archive double-buffering"],
        border="#8C96AA", fill="#FFFFFF")
    box(1600, 1130, 680, 180,
        "Verified Extracted Files",
        ["1.00x-1.12x peak disk footprint", "Bit-exact CRC32 output"],
        border="#8C96AA", fill="#FFFFFF")

    img1.save(FIG_DIR / "fig1_architecture.tiff", dpi=(600, 600), compression="tiff_deflate")

    # ------------------------------------------------------------------
    # Figure 2: 256 MB Comparative Peak Disk & Amplification + 6-Scenario Chart (2400 x 1250)
    # ------------------------------------------------------------------
    w2, h2 = 2400, 1250
    img2 = Image.new("RGB", (w2, h2), "#FFFFFF")
    d2 = ImageDraw.Draw(img2)
    d2.text((80, 45), "Peak Storage Amplification: Baseline (2.00x) vs. Unbox", fill="#1E222B", font=f_title)
    d2.text((80, 104), "Measured live on Windows 11 NTFS (Java 21.0.12.1); lower bars indicate lower peak disk consumption", fill="#5D6678", font=f_sub)

    # Legend
    d2.rectangle([1560, 52, 1605, 86], fill="#B8BFCF", outline="#4A5568", width=2)
    d2.text((1620, 50), "Traditional (2x)", fill="#1E222B", font=f_small)
    d2.rectangle([1880, 52, 1925, 86], fill="#D96B8C", outline="#8B2E4B", width=2)
    d2.text((1940, 50), "Unbox Peak Disk", fill="#1E222B", font=f_small)

    # Plot rows combining 256MB baseline + Unbox modes + metrics.csv scenarios
    bars = []
    # Extract 256MB_STORED
    trad_256 = [r for r in spe_rows if r["experiment"] == "256MB_STORED" and "Traditional" in r["mode"]][0]
    rem_256 = [r for r in spe_rows if r["experiment"] == "256MB_STORED" and "Remote" in r["mode"]][0]
    loc_256 = [r for r in spe_rows if r["experiment"] == "256MB_STORED" and "Local" in r["mode"]][0]
    bars.append(("256 MB STORED: Traditional vs Remote Stream", float(trad_256["peak_disk_mb"]), float(rem_256["peak_disk_mb"]), "1.00x (-50.0%)"))
    bars.append(("256 MB STORED: Traditional vs Local Truncate", float(trad_256["peak_disk_mb"]), float(loc_256["peak_disk_mb"]), "1.12x (-43.9%)"))

    for sr in sim_rows:
        t_mb = float(sr["traditional_peak_disk_bytes"]) / (1024 * 1024)
        u_mb = float(sr["unbox_peak_disk_bytes"]) / (1024 * 1024)
        pct = 100.0 * (1.0 - u_mb / t_mb)
        bars.append((sr["scenario"], t_mb, u_mb, f"-{pct:.1f}%"))

    chart_x = 760
    chart_w = 1340
    max_mb = 550.0
    start_y = 185
    row_h = 120

    for tick in [0, 100, 200, 300, 400, 500]:
        tx = chart_x + int((tick / max_mb) * chart_w)
        d2.line([tx, start_y - 20, tx, start_y + len(bars) * row_h - 15], fill="#E2E8F0", width=3)
        d2.text((tx - 35, start_y + len(bars) * row_h + 10), f"{tick} MB", fill="#4A5568", font=f_small)

    for idx, (label, t_val, u_val, note) in enumerate(bars):
        y = start_y + idx * row_h
        d2.text((80, y + 25), label, fill="#1E222B", font=f_small)
        tw = max(12, int((t_val / max_mb) * chart_w))
        uw = max(12, int((u_val / max_mb) * chart_w))

        d2.rounded_rectangle([chart_x, y + 6, chart_x + tw, y + 44], radius=8, fill="#B8BFCF", outline="#64748B", width=2)
        d2.text((chart_x + tw + 18, y + 10), f"{t_val:.1f} MB", fill="#4A5568", font=f_small)

        d2.rounded_rectangle([chart_x, y + 52, chart_x + uw, y + 90], radius=8, fill="#D96B8C", outline="#9D3556", width=2)
        d2.text((chart_x + uw + 18, y + 56), f"{u_val:.1f} MB ({note})", fill="#9D3556", font=f_small)

    img2.save(FIG_DIR / "fig2_disk_amplification.tiff", dpi=(600, 600), compression="tiff_deflate")

    # ------------------------------------------------------------------
    # Figure 3: Thread Scaling Throughput Chart (2400 x 1100, 600 DPI)
    # ------------------------------------------------------------------
    scale_rows = [r for r in spe_rows if r["experiment"] == "THREAD_SCALING_128MB"]
    w3, h3 = 2400, 1100
    img3 = Image.new("RGB", (w3, h3), "#FFFFFF")
    d3 = ImageDraw.Draw(img3)
    d3.text((80, 45), "Multi-Connection HTTP Range Throughput Scaling (128 MB ZIP)", fill="#1E222B", font=f_title)
    d3.text((80, 104), "Simulated per-stream throttle of 25 Mbps (3.125 MB/s) across Virtual-Thread chunk workers", fill="#5D6678", font=f_sub)

    ox, oy = 260, 880
    pw, ph = 1880, 640
    d3.line([ox, oy, ox + pw, oy], fill="#1E222B", width=5)
    d3.line([ox, oy, ox, oy - ph], fill="#1E222B", width=5)

    max_mbps = 240.0
    for ytick in [0, 50, 100, 150, 200]:
        yy = oy - int((ytick / max_mbps) * ph)
        d3.line([ox, yy, ox + pw, yy], fill="#E2E8F0", width=3)
        d3.text((110, yy - 16), f"{ytick} Mbps", fill="#4A5568", font=f_small)

    pts = []
    bar_w = 220
    labels = []
    for idx, sr in enumerate(scale_rows):
        mbps = float(sr["throughput_mbps"])
        ms = int(sr["time_ms"])
        cx = ox + 260 + idx * 450
        bh = int((mbps / max_mbps) * ph)
        d3.rounded_rectangle([cx - bar_w // 2, oy - bh, cx + bar_w // 2, oy], radius=12, fill="#D96B8C", outline="#8B2E4B", width=3)
        d3.text((cx - 70, oy + 24), sr["mode"], fill="#1E222B", font=f_small)
        d3.text((cx - 70, oy + 58), f"({ms / 1000.0:.2f}s)", fill="#5D6678", font=f_small)
        pts.append((cx, oy - bh))
        labels.append((cx, oy - bh, f"{mbps:.1f} Mbps"))

    for i in range(len(pts) - 1):
        d3.line([pts[i], pts[i + 1]], fill="#1E222B", width=5)

    for px, py in pts:
        d3.ellipse([px - 9, py - 9, px + 9, py + 9], fill="#1E222B", outline="#FFFFFF", width=3)

    for cx, top_y, txt in labels:
        # Offset left of the upward-sloping trend line and add a white halo so the line never crosses text
        lx = cx - 150
        ly = top_y - 54
        d3.rounded_rectangle([lx - 10, ly - 6, lx + 185, ly + 36], radius=8, fill="#FFFFFF")
        d3.text((lx, ly), txt, fill="#9D3556", font=f_bold)

    img3.save(FIG_DIR / "fig3_thread_scaling.tiff", dpi=(600, 600), compression="tiff_deflate")

    # ------------------------------------------------------------------
    # Figure 4: Composite Desktop & CLI Screenshot Figure (300 DPI)
    # ------------------------------------------------------------------
    im_light = Image.open(SCREEN_DIR / "desktop-light.png").convert("RGB")
    im_dark = Image.open(SCREEN_DIR / "desktop-dark.png").convert("RGB")
    im_pick = Image.open(SCREEN_DIR / "preview-picker.png").convert("RGB")
    im_cli = Image.open(SCREEN_DIR / "cli-demo.png").convert("RGB")

    cw, ch = 1200, 800
    comp = Image.new("RGB", (cw * 2 + 60, ch * 2 + 120), "#FFFFFF")
    dc = ImageDraw.Draw(comp)
    f_cap = load_font("bold", 26)

    def paste_panel(src, px, py, caption):
        resized = src.resize((cw, ch), Image.Resampling.LANCZOS)
        comp.paste(resized, (px, py))
        dc.rectangle([px, py, px + cw, py + ch], outline="#B8BFCF", width=3)
        dc.text((px + 12, py + ch + 10), caption, fill="#1E222B", font=f_cap)

    paste_panel(im_light, 20, 20, "(a) Unbox Desktop (Light Mode: Remote 208 GB Stream)")
    paste_panel(im_dark, cw + 40, 20, "(b) Unbox Desktop (Dark Mode: Local NTFS Hole-Punch)")
    paste_panel(im_pick, 20, ch + 70, "(c) Remote Archive Entry Picker Dialog")
    paste_panel(im_cli, cw + 40, ch + 70, "(d) Standalone CLI (unbox.exe)")

    comp.save(FIG_DIR / "fig4_user_interfaces.tiff", dpi=(300, 300), compression="tiff_deflate")
    return spe_rows, sim_rows


def build_pdf(spe_rows, sim_rows):
    pdf_path = SPE_DIR / "Unbox_Wiley_SPE_Manuscript.pdf"
    doc = SimpleDocTemplate(
        str(pdf_path),
        pagesize=letter,
        leftMargin=1.0 * inch,
        rightMargin=1.0 * inch,
        topMargin=0.9 * inch,
        bottomMargin=0.9 * inch,
        title="Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker",
        author="Inbathamizhan S",
    )

    styles = getSampleStyleSheet()
    # Wiley SPE style: 12-pt single-column, single-spaced, Times Roman & Courier for code
    s_title = ParagraphStyle("SPETitle", parent=styles["Normal"], fontName="Times-Bold", fontSize=16, leading=20, spaceAfter=8)
    s_meta = ParagraphStyle("SPEMeta", parent=styles["Normal"], fontName="Times-Roman", fontSize=11, leading=14, spaceAfter=4)
    s_meta_j = ParagraphStyle("SPEMetaJ", parent=s_meta, alignment=TA_JUSTIFY)
    s_h1 = ParagraphStyle("SPEH1", parent=styles["Normal"], fontName="Times-Bold", fontSize=13, leading=16, spaceBefore=12, spaceAfter=6)
    s_h2 = ParagraphStyle("SPEH2", parent=styles["Normal"], fontName="Times-Bold", fontSize=12, leading=15, spaceBefore=8, spaceAfter=4)
    s_body = ParagraphStyle("SPEBody", parent=styles["Normal"], fontName="Times-Roman", fontSize=12, leading=15, spaceAfter=6, alignment=TA_JUSTIFY)
    s_keywords = ParagraphStyle("SPEKey", parent=s_body, alignment=TA_LEFT)
    s_caption = ParagraphStyle("SPECap", parent=styles["Normal"], fontName="Times-Italic", fontSize=10.5, leading=13, spaceBefore=4, spaceAfter=8)
    s_code = ParagraphStyle("SPECode", parent=styles["Normal"], fontName="Courier", fontSize=9.5, leading=11.5, leftIndent=14, spaceAfter=6)
    s_ref = ParagraphStyle("SPERef", parent=styles["Normal"], fontName="Times-Roman", fontSize=10.0, leading=12.0, leftIndent=18, firstLineIndent=-18, spaceAfter=2.5)

    story = []

    # ---- TITLE PAGE ----
    story.append(Paragraph("Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker", s_title))
    story.append(Paragraph("<b>Short Running Title:</b> Unbox: Zero-Overhead Streaming and In-Place Archive Extraction", s_meta))
    story.append(Paragraph("<b>Author:</b> Inbathamizhan S<super>1</super>*", s_meta))
    story.append(Paragraph("<b>Affiliation:</b> <super>1</super>Department of Computer Science and Engineering, Kalasalingam Academy of Research and Education, Virudhunagar, Tamil Nadu, India", s_meta))
    story.append(Paragraph("<b>ORCID:</b> https://orcid.org/0009-0008-3813-4772", s_meta))
    story.append(Paragraph("<b>Corresponding Author:</b> Inbathamizhan S | Email: itzz.inba05@gmail.com | Virudhunagar, Tamil Nadu, India", s_meta))
    story.append(Spacer(1, 8))

    story.append(Paragraph("Statements and Declarations", s_h2))
    story.append(Paragraph("<b>Data Availability Statement:</b> The complete Java 21 source code, unit tests, simulation harness, empirical CSV datasets, and figure generation scripts supporting the findings of this study are openly available on GitHub at https://github.com/itzz-inbathamizhanS/unbox (MIT License).", s_meta_j))
    story.append(Paragraph("<b>Funding Statement:</b> This work received no specific grant from any funding agency in the public, commercial, or not-for-profit sectors.", s_meta))
    story.append(Paragraph("<b>Conflict of Interest Disclosure:</b> The author declares no conflict of interest.", s_meta))
    story.append(Spacer(1, 8))

    story.append(Paragraph("Practitioner Points", s_h2))
    story.append(Paragraph("1. Unbox eliminates the traditional 2x disk-space penalty by streaming remote ZIP, 7z, and compressed TAR archives directly from HTTP Range requests into CRC32-verified files without storing the container.", s_meta_j))
    story.append(Paragraph("2. For archives already on disk, Unbox minimizes peak storage using preflight space verification, reverse ZIP tail-truncation, and OS sparse hole-punching (NTFS FSCTL_SET_ZERO_DATA and Linux fallocate).", s_meta_j))
    story.append(Paragraph("3. Atomic checkpoints (.unbox-journal) and 16 MB chunk-level staging (.unbox-part) enable crash-safe resumption on unstable connections.", s_meta_j))
    story.append(Spacer(1, 8))

    story.append(Paragraph("Abstract", s_h1))
    abstract_text = (
        "Acquiring and unpacking multi-gigabyte archives such as machine learning model checkpoints, scientific datasets, "
        "and software distributions typically follows a two-phase download-then-extract workflow that imposes at least a 2x "
        "peak disk-space penalty: storage must simultaneously accommodate both the downloaded container and its extracted payload. "
        "Existing partial-download ZIP clients operate exclusively over HTTP without local disk reclamation, whereas local "
        "in-place extractors operate strictly offline and require full prior download. We present Unbox, an open-source Java 21 "
        "software system that unifies network zero-archive streaming and filesystem-level in-place reclamation across ZIP, "
        "7z, RAR, TAR variants, and split multi-part archives through independent command-line and desktop applications. "
        "Over HTTP/2, Unbox reads remote ZIP Central Directories via bounded byte-range caching while skipping eager local "
        "header scans, extracts selected entries over continuous and parallel 16 MB range streams, and validates CRC32 "
        "checksums before atomic staging promotion. Locally, Unbox executes preflight space feasibility checks and reclaims "
        "disk blocks incrementally via reverse tail-truncation or 64 KB-aligned kernel sparse hole-punching backed by atomic "
        "crash-recovery journals. Empirical evaluations on Windows 11 NTFS demonstrate that Unbox reduces peak storage on a "
        "256 MB archive from 512.00 MB (2.00x) to 256.00 MB (1.00x) during remote streaming and 287.25 MB (1.12x) during local "
        "in-place extraction, scales linearly from 25.0 Mbps (1 thread) to 200.1 Mbps (8 threads), and indexes a live "
        "208.62 GB remote ZIP archive in approximately 3 seconds while reading only 102.90 KB."
    )
    story.append(Paragraph(abstract_text, s_body))
    story.append(Paragraph("<b>Keywords:</b> streaming decompression; HTTP range requests; sparse files; in-place extraction; archive formats; storage optimization", s_keywords))
    story.append(PageBreak())

    # ---- SECTION 1: INTRODUCTION ----
    story.append(Paragraph("1. Introduction", s_h1))
    story.append(Paragraph(
        "Modern software artifacts, containerized SDKs, genomic repositories, and deep-learning model weights regularly exceed "
        "50 to 200 GB and are packaged in compressed archive formats such as ZIP, 7z, RAR, compressed TAR (.tar.gz, .tar.zst, "
        ".tar.xz), or split multi-part volumes (.001). Under conventional download-and-extract workflows, a user downloading a "
        "200 GB archive must reserve 400 GB or more of free disk space until extraction finishes and the original archive is manually "
        "deleted. On cloud virtual machines, developer laptops, and shared workstations where storage capacity is tightly "
        "provisioned, this 2x storage amplification frequently prevents extraction even when the final payload fits comfortably on disk.",
        s_body
    ))
    story.append(Paragraph(
        "Addressing this bottleneck requires overcoming two orthogonal structural constraints. First, indexed archive containers "
        "such as ZIP<super>1</super> and 7z store their authoritative file directories at the end of the byte stream, forcing naive "
        "HTTP clients to download the entire archive before discovering file offsets. Second, linear compressed streams such as "
        ".tar.gz and solid 7z archives must be decoded sequentially from byte zero, precluding simple tail truncation when reclaiming "
        "space from archives already stored locally.",
        s_body
    ))
    story.append(Paragraph(
        "This paper presents the design, implementation, and empirical evaluation of <b>Unbox</b>, an open-source Java 21 toolkit "
        "that eliminates double-storage amplification across both remote acquisition and local extraction workflows. Aligned with "
        "practical software systems engineering, Unbox shares a pure-Java core library (unbox-core) across two independent "
        "deliverables: a fast console CLI (unbox-cli) and a standalone desktop application (unbox-desktop) featuring an embedded "
        "Spring Boot Virtual-Thread queue and Swing/FlatLaf interface.",
        s_body
    ))

    # ---- SECTION 2: BACKGROUND AND RELATED WORK ----
    story.append(Paragraph("2. Background and Related Work", s_h1))
    story.append(Paragraph(
        "Archive container layouts dictate whether random access or linear streaming is possible. According to the PKWARE APPNOTE "
        "specification,<super>1</super> a ZIP container prepends a Local File Header (signature 0x04034b50) to each entry payload and "
        "appends a Central Directory (0x02014b50) plus End of Central Directory (EOCD) record at the tail. Standard HTTP/1.1 and "
        "HTTP/2 semantics under IETF RFC 9110<super>2</super> enable partial byte retrieval via Accept-Ranges, Range, and 206 Partial "
        "Content responses, allowing compliant clients to retrieve tail metadata first before fetching individual file ranges.",
        s_body
    ))
    story.append(Paragraph(
        "Several open-source utilities leverage RFC 9110 Range requests to inspect or selectively extract remote ZIP files, including "
        "unzip-http,<super>3</super> python-remotezip,<super>4</super> zipwire,<super>5</super> and unzip-http-go.<super>6</super> "
        "Forward-only parsers such as stream-unzip<super>7</super> and browser extensions such as DirectExtract or StreamSaver.js "
        "paired with zip.js avoid persisting the container during browser downloads. However, these tools are restricted strictly to "
        "the ZIP format, lack multi-chunk resumable recovery for multi-gigabyte entries, and provide no mechanism to shrink archives "
        "already present on local drives. Virtual filesystem tools such as archivemount<super>8</super> expose compressed files as "
        "read-only FUSE directories, sacrificing native I/O performance and failing to produce real writable output folders.",
        s_body
    ))
    story.append(Paragraph(
        "In parallel, Rapidgzip<super>9</super> demonstrated multi-core DEFLATE decompression and random seeking via speculative "
        "block boundary detection and cache prefetching, highlighting both the throughput gains of prefetch caching and the latency "
        "cost of uncached random seeks. For local storage reclamation, Windows NTFS/ReFS<super>10</super> and Linux POSIX filesystems "
        "expose kernel sparse hole-punching primitives (FSCTL_SET_ZERO_DATA and fallocate with FALLOC_FL_PUNCH_HOLE, respectively), "
        "widely studied in compressed database storage engines.<super>11</super> HatchZip<super>12</super> pioneered combining "
        "reverse tail truncation, forward hole punching, and atomic journaling for local archives, but operates exclusively offline. "
        "Table 1 summarizes how Unbox bridges these previously disconnected capabilities.",
        s_body
    ))

    # Shared wrapped table styles (prevents cell overlap)
    s_tbl = ParagraphStyle("SPETbl", parent=styles["Normal"], fontName="Times-Roman", fontSize=8.0, leading=10.0)
    s_tbl_c = ParagraphStyle("SPETblC", parent=s_tbl, alignment=1)
    s_tbl_b = ParagraphStyle("SPETblB", parent=styles["Normal"], fontName="Times-Bold", fontSize=8.0, leading=10.0)
    s_tbl_bc = ParagraphStyle("SPETblBC", parent=s_tbl_b, alignment=1)

    # Table 1: Comparative Prior Art
    t1_data = [
        [Paragraph("System / Work", s_tbl_b), Paragraph("Remote<br/>Stream", s_tbl_bc), Paragraph("Selective<br/>Pick", s_tbl_bc), Paragraph("Multi-<br/>Chunk", s_tbl_bc), Paragraph("Local<br/>Shrink", s_tbl_bc), Paragraph("Crash<br/>Journal", s_tbl_bc), Paragraph("Supported Formats", s_tbl_bc)],
        [Paragraph("Standard (7-Zip / unzip)", s_tbl), "No", "No", "No", "No", "No", Paragraph("All", s_tbl_c)],
        [Paragraph("unzip-http / remotezip", s_tbl), "ZIP only", "ZIP only", "No", "No", "No", Paragraph("ZIP", s_tbl_c)],
        [Paragraph("Rapidgzip (HPDC '23)", s_tbl), "No", "Seek .gz", "CPU cores", "No", "No", Paragraph("Gzip", s_tbl_c)],
        [Paragraph("HatchZip", s_tbl), "No", "No", "No", "Yes", "Yes", Paragraph("ZIP, 7z, RAR, TAR", s_tbl_c)],
        [Paragraph("<b>Unbox (This Work)</b>", s_tbl), "Yes", "Yes", "Yes (16 MB)", "Yes", "Yes", Paragraph("<b>ZIP, 7z, RAR, TAR, Split</b>", s_tbl_c)],
    ]
    t1 = Table(t1_data, colWidths=[1.40*inch, 0.78*inch, 0.80*inch, 0.82*inch, 0.76*inch, 0.76*inch, 1.18*inch])
    t1.setStyle(TableStyle([
        ("FONTNAME", (0, 0), (-1, -1), "Times-Roman"),
        ("FONTSIZE", (0, 0), (-1, -1), 8.2),
        ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
        ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8ECF2")),
        ("BACKGROUND", (0, -1), (-1, -1), colors.HexColor("#FDF0F4")),
        ("GRID", (0, 0), (-1, -1), 0.5, colors.HexColor("#94A3B8")),
        ("ALIGN", (1, 0), (-1, -1), "CENTER"),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
    ]))
    story.append(Paragraph("<b>Table 1.</b> Comparison of Unbox against prior archive extraction and decompression tools.", s_caption))
    story.append(t1)
    story.append(Spacer(1, 10))

    # ---- SECTION 3: MATERIALS AND METHODS (SYSTEM ARCHITECTURE) ----
    story.append(Paragraph("3. System Architecture and Implementation", s_h1))
    story.append(Paragraph(
        "Unbox is engineered in Java 21 LTS as a three-module Maven project without runtime service coupling (Figure 1). Both "
        "unbox-cli and unbox-desktop embed unbox-core at compile time, avoiding background daemon dependencies or open localhost "
        "ports while sharing identical extraction, preflight, and recovery semantics.",
        s_body
    ))

    story.append(KeepTogether([
        RLImage(str(FIG_DIR / "fig1_architecture.tiff"), width=6.4*inch, height=3.68*inch),
        Paragraph("<b>Figure 1.</b> Modular software architecture of Unbox showing compile-time code sharing across standalone CLI and Desktop deliverables.", s_caption),
    ]))

    story.append(Paragraph("3.1 Remote Zero-Archive Streaming and Single-Pass Indexing", s_h2))
    story.append(Paragraph(
        "When probing a remote URL, HttpRangeClient issues an HTTP HEAD request followed by a 1-byte GET Range fallback (bytes=0-0) "
        "to handle CDNs that omit Accept-Ranges on HEAD responses. Critically, readRange rejects unexpected 200 OK full-body "
        "responses when start > 0 and reads strictly via bounded streams, preventing memory exhaustion on misbehaving servers.",
        s_body
    ))
    story.append(Paragraph(
        "During initial testing against a 208.62 GB (154-entry) remote ZIP container, Apache Commons Compress ZipFile eagerly "
        "scanned every Local File Header across the entire file by default, triggering hundreds of unnecessary range requests. "
        "Configuring ZipFile with setIgnoreLocalFileHeader(true) over a 256 KB-paged LRU SeekableByteChannel limits directory "
        "inspection strictly to the tail Central Directory (102.90 KB total transferred in ~3 seconds). For payload extraction, "
        "Unbox resolves the 30-byte Local File Header offset once per selected entry and opens a continuous Range stream "
        "(STORED directly or DEFLATED via nowrap InflaterInputStream). STORED entries >= 32 MB are partitioned into resumable "
        "16 MB chunks written concurrently via Virtual Threads into a staging .unbox-part FileChannel.",
        s_body
    ))

    code_listing = "\n".join([
        "static long resolveDataOffset(HttpRangeClient c, URI u,",
        "                              Map<String, String> hdrs,",
        "                              long lfhOffset) throws Exception {",
        "    byte[] lfh = c.readRange(u, hdrs, lfhOffset, 30);",
        "    ByteBuffer bb = ByteBuffer.wrap(lfh)",
        "                              .order(ByteOrder.LITTLE_ENDIAN);",
        "    int nameLen  = Short.toUnsignedInt(bb.getShort(26));",
        "    int extraLen = Short.toUnsignedInt(bb.getShort(28));",
        "    return lfhOffset + 30L + nameLen + extraLen;",
        "}",
    ])
    story.append(KeepTogether([
        Paragraph("Listing 1 shows the core local-header offset resolution routine (formatted in 70-character ASCII lines):", s_body),
        Preformatted(code_listing, s_code),
        Paragraph("<b>Listing 1.</b> Single-request Local File Header data-offset calculation in ZipHandler (all lines <= 70 ASCII chars).", s_caption),
    ]))

    story.append(Paragraph("3.2 Local In-Place Shrinking and Crash-Safe Journaling", s_h2))
    story.append(Paragraph(
        "Before altering a local archive, PreflightAnalyzer evaluates usable disk space, estimated uncompressed output, largest "
        "single entry, and underlying filesystem sparse capability (FileStore.type() checking NTFS/ReFS on Windows and "
        "ext4/xfs/btrfs/f2fs/tmpfs on Linux). Based on container structure, Unbox selects one of three shrink strategies:",
        s_body
    ))
    story.append(Paragraph(
        "<b>(1) Reverse Tail-Truncation (ZIP):</b> Entries are sorted in descending order of Local Header offset (tail to front). "
        "After each entry finishes streaming and passes CRC32 validation, FileChannel.truncate(localHeaderOffset) reclaims the "
        "completed tail immediately. For individual entries larger than 64 MB, mid-entry NTFS sparse holes are also punched.<br/>"
        "<b>(2) Forward Sparse Hole-Punching (.tar.*, .7z, .rar):</b> ForwardHolePunchingInputStream wraps kernel DeviceIoControl "
        "calls (FSCTL_SET_SPARSE + FSCTL_SET_ZERO_DATA aligned to 64 KB clusters via JNA on Windows, or POSIX fallocate on Linux) "
        "while preserving a 1 MB safety tail behind the cursor so buffered decompressors never read zeroed blocks.<br/>"
        "<b>(3) Split Volume Cleanup (.001, .partN.rar):</b> SplitSeekableChannel stitches parts virtually, records all volume "
        "paths upfront prior to extraction, and deletes completed leading volumes sequentially as the extraction cursor advances.",
        s_body
    ))
    story.append(Paragraph(
        "To guarantee crash resilience and data integrity, ExtractionSupport stages every output file in a temporary .unbox-part "
        "file, computes CRC32 incrementally, and atomically updates .unbox-journal (via temporary file + ATOMIC_MOVE) only after "
        "checksum verification and flush succeed. Transient HTTP/5xx/429 failures trigger up to four exponential-backoff retries.",
        s_body
    ))

    story.append(Paragraph("3.3 Development Methodology and AI Tooling Disclosure", s_h2))
    story.append(Paragraph(
        "In accordance with Wiley publishing integrity guidelines, we disclose that an AI coding and editorial assistant "
        "(Google Antigravity / Gemini) was used during development to assist with Java boilerplate scaffolding, Swing/FlatLaf "
        "layout refinement, Python benchmark charting/PDF formatting scripts, and language polishing. All architectural decisions, "
        "experimental executions, unit test suites, live network/NTFS measurements, and scientific claims were directed, inspected, "
        "and verified by the human author, who takes full responsibility for the accuracy and integrity of the codebase and manuscript.",
        s_body
    ))

    # ---- SECTION 4: EMPIRICAL EVALUATION ----
    story.append(Paragraph("4. Results and Empirical Evaluation", s_h1))
    story.append(Paragraph(
        "We evaluated Unbox on Windows 11 (x86_64 NTFS, Oracle JDK 21.0.12.1) across four reproducible test suites: (A) 256 MB "
        "comparative workloads comparing Traditional Download+Unzip against Unbox Remote Streaming and Local In-Place Shrinking; "
        "(B) multi-connection scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-stream network throttle; "
        "(C) six real-time end-to-end simulations including dropout chunk resumption, NTFS cluster accounting via Windows "
        "GetCompressedFileSize, and split-volume deletion; and (D) remote directory indexing of an external 208.62 GB archive.",
        s_body
    ))

    # Table 2: 256 MB Evaluation
    t2_data = [[
        Paragraph("Workload", s_tbl_b),
        Paragraph("Mode", s_tbl_b),
        Paragraph("Archive<br/>(MB)", s_tbl_bc),
        Paragraph("Output<br/>(MB)", s_tbl_bc),
        Paragraph("Peak Disk<br/>(MB)", s_tbl_bc),
        Paragraph("Storage<br/>Amp.", s_tbl_bc),
        Paragraph("Time<br/>(ms)", s_tbl_bc),
        Paragraph("Speed<br/>(Mbps)", s_tbl_bc),
    ]]
    for r in spe_rows:
        if r["experiment"].startswith("256MB"):
            wl_label = r["experiment"].replace("_", " ")
            t2_data.append([
                Paragraph(wl_label, s_tbl),
                Paragraph(r["mode"], s_tbl),
                r["archive_mb"], r["output_mb"],
                r["peak_disk_mb"], r["amplification"] + "x", r["time_ms"], r["throughput_mbps"]
            ])
    t2 = Table(t2_data, colWidths=[0.95*inch, 1.55*inch, 0.65*inch, 0.65*inch, 0.72*inch, 0.68*inch, 0.62*inch, 0.68*inch])
    t2.setStyle(TableStyle([
        ("FONTNAME", (0, 0), (-1, -1), "Times-Roman"),
        ("FONTSIZE", (0, 0), (-1, -1), 8.2),
        ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
        ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8ECF2")),
        ("GRID", (0, 0), (-1, -1), 0.5, colors.HexColor("#94A3B8")),
        ("ALIGN", (2, 0), (-1, -1), "CENTER"),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
    ]))
    story.append(Paragraph("<b>Table 2.</b> Comparative storage amplification and throughput on 256 MB STORED and DEFLATED archives.", s_caption))
    story.append(t2)
    story.append(Spacer(1, 8))

    story.append(KeepTogether([
        RLImage(str(FIG_DIR / "fig2_disk_amplification.tiff"), width=6.4*inch, height=3.33*inch),
        Paragraph("<b>Figure 2.</b> Observed peak disk footprint across 256 MB comparative benchmarks and 6 real-time environment simulations.", s_caption),
    ]))

    story.append(Paragraph(
        "As shown in Table 2 and Figure 2, Traditional Download+Unzip on the 256 MB STORED dataset required 512.00 MB of peak "
        "disk capacity (2.00x amplification). Unbox Remote Stream reduced peak disk consumption to 256.00 MB (1.00x, 50.0% "
        "reduction), while Local In-Place Reverse Truncation peaked at 287.25 MB (1.12x, freeing space after every 32 MB shard). "
        "On the 256 MB compressible JSONL DEFLATED dataset (0.87 MB compressed archive), Unbox streamed and decompressed all "
        "256.00 MB in 613 ms with 1.00x peak disk and only 0.99 MB total HTTP traffic.",
        s_body
    ))

    # Table 3: Thread scaling + 6-scenario summary
    t3_data = [[
        Paragraph("Simulation Scenario / Concurrency", s_tbl_b),
        Paragraph("Time<br/>(ms)", s_tbl_bc),
        Paragraph("Network<br/>Read", s_tbl_bc),
        Paragraph("Traditional<br/>Peak", s_tbl_bc),
        Paragraph("Unbox<br/>Peak", s_tbl_bc),
        Paragraph("Verified Outcome", s_tbl_b),
    ]]
    for r in spe_rows:
        if r["experiment"] == "THREAD_SCALING_128MB":
            t3_data.append([
                Paragraph("Thread Scaling: " + r["mode"], s_tbl),
                r["time_ms"], r["network_mb"] + " MB",
                "256.00 MB", r["peak_disk_mb"] + " MB",
                Paragraph(r["throughput_mbps"] + " Mbps", s_tbl),
            ])
    for sr in sim_rows:
        t_mb = float(sr["traditional_peak_disk_bytes"]) / (1024 * 1024)
        u_mb = float(sr["unbox_peak_disk_bytes"]) / (1024 * 1024)
        n_mb = float(sr["network_bytes"]) / (1024 * 1024)
        t3_data.append([
            Paragraph(sr["scenario"], s_tbl),
            sr["elapsed_ms"], f"{n_mb:.2f} MB",
            f"{t_mb:.2f} MB", f"{u_mb:.2f} MB",
            Paragraph(sr["proof_note"], s_tbl),
        ])
    t3 = Table(t3_data, colWidths=[1.65*inch, 0.60*inch, 0.78*inch, 0.82*inch, 0.75*inch, 1.90*inch], repeatRows=1)
    t3.setStyle(TableStyle([
        ("FONTNAME", (0, 0), (-1, -1), "Times-Roman"),
        ("FONTSIZE", (0, 0), (-1, -1), 8.2),
        ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
        ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8ECF2")),
        ("GRID", (0, 0), (-1, -1), 0.5, colors.HexColor("#94A3B8")),
        ("ALIGN", (1, 0), (4, -1), "CENTER"),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
    ]))
    story.append(Paragraph("<b>Table 3.</b> Multi-connection HTTP Range scaling (25 Mbps/stream throttle) and six real-time environment simulations.", s_caption))
    story.append(t3)
    story.append(Spacer(1, 8))

    story.append(KeepTogether([
        RLImage(str(FIG_DIR / "fig3_thread_scaling.tiff"), width=6.4*inch, height=2.93*inch),
        Paragraph("<b>Figure 3.</b> Linear throughput scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-connection throttle.", s_caption),
    ]))

    story.append(Paragraph(
        "Under a 25 Mbps per-connection server throttle (Figure 3), aggregate throughput scaled nearly linearly from 25.0 Mbps "
        "(1 thread, 42,979 ms) to 50.0 Mbps (2 threads, 21,484 ms), 96.6 Mbps (4 threads, 11,114 ms), and 200.1 Mbps (8 threads, "
        "5,366 ms). In Simulation 2 (mid-stream dropout on a 48 MB STORED entry), resuming from the persisted .unbox-part and "
        ".unbox-journal fetched only 32.00 MB rather than restarting from zero. In Simulation 5 (80 MB .tar.gz), querying live "
        "NTFS physical allocation via GetCompressedFileSize verified an 84.56 MB physical peak compared to 160.02 MB traditionally, "
        "reclaiming 80.02 MB mid-stream. Figure 4 illustrates both standalone applications in operation.",
        s_body
    ))

    story.append(KeepTogether([
        RLImage(str(FIG_DIR / "fig4_user_interfaces.tiff"), width=6.4*inch, height=4.34*inch),
        Paragraph("<b>Figure 4.</b> Unbox standalone applications: (a) Desktop Light Mode, (b) Desktop Dark Mode, (c) Remote Entry Picker, and (d) Standalone CLI.", s_caption),
    ]))

    # ---- SECTION 5: DISCUSSION ----
    story.append(Paragraph("5. Discussion and Limitations", s_h1))
    story.append(Paragraph(
        "Several operational constraints govern zero-overhead extraction. First, remote random-access indexing for ZIP and 7z "
        "requires server support for HTTP 206 Partial Content; when a server ignores Range headers, Unbox falls back cleanly to "
        "sequential extraction for ZIP and TAR streams but cannot stream 7z without temporary space. Second, mid-stream sparse "
        "hole-punching requires an extent-supporting filesystem (NTFS/ReFS or Linux ext4/xfs/btrfs); PreflightAnalyzer detects "
        "exFAT/FAT32 drives and warns users before execution. Third, while RAR4 archives decode natively in Java, proprietary "
        "RAR5 containers rely on external 7z or UnRAR executables if present on the host system.",
        s_body
    ))

    # ---- SECTION 6: CONCLUSION ----
    story.append(Paragraph("6. Conclusion", s_h1))
    story.append(Paragraph(
        "Unbox demonstrates that combining RFC 9110 HTTP Range streaming, single-pass Central Directory indexing, 16 MB chunked "
        "recovery, and OS-level sparse cluster reclamation eliminates the 2x storage amplification inherent to conventional "
        "archive workflows. Packaged as independent Java 21 CLI and Desktop deliverables under the MIT license, Unbox provides a "
        "practical, crash-safe solution for storage-constrained systems handling multi-gigabyte distributions.",
        s_body
    ))

    story.append(Paragraph("Acknowledgements", s_h1))
    story.append(Paragraph(
        "The author thanks the open-source contributors behind Apache Commons Compress, Picocli, Spring Boot, FlatLaf, and Java "
        "Native Access (JNA).",
        s_body
    ))

    # ---- REFERENCES (AMA STYLE) ----
    story.append(Paragraph("References", s_h1))
    refs = [
        "1. PKWARE Inc. .ZIP File Format Specification (APPNOTE.TXT). https://pkware.cachefly.net/webdocs/casestudies/APPNOTE.TXT. Accessed December 8, 2026.",
        "2. Fielding RT, Nottingham M, Reschke J. HTTP Semantics (RFC 9110). Internet Engineering Task Force (IETF); 2022. doi:10.17487/RFC9110.",
        "3. Pw S. unzip-http: Remote ZIP Extraction via HTTP Range Requests. GitHub. https://github.com/saulpw/unzip-http. Accessed December 8, 2026.",
        "4. gtsystem. python-remotezip: Access ZIP Archives over HTTP Range Requests. GitHub. https://github.com/gtsystem/python-remotezip. Accessed December 8, 2026.",
        "5. Heimes C. zipwire: Async and Sync Remote ZIP Reader. GitHub. https://github.com/tiran/zipwire. Accessed December 8, 2026.",
        "6. unzip-http-go. Lightweight Go CLI for Remote ZIP Extraction. GitHub. https://github.com/unzip-http-go. Accessed December 8, 2026.",
        "7. Chisnall M. stream-unzip: Python Library for Streaming ZIP Decompression. PyPI. https://pypi.org/project/stream-unzip/. Accessed December 8, 2026.",
        "8. Andrejow T, et al. archivemount: FUSE Filesystem for Mounting Archives. Linux FUSE Project; 2020.",
        "9. Knespel M, Brunst H. Rapidgzip: Parallel Decompression and Seeking in Gzip Files Using Cache Prefetching. Proc 32nd ACM Int Symp High-Perform Parallel Distrib Comput (HPDC '23). 2023. doi:10.1145/3588195.3592992.",
        "10. Microsoft Corporation. Sparse Files and FSCTL_SET_ZERO_DATA (Win32 File Management API). Microsoft Learn. https://learn.microsoft.com/en-us/windows/win32/fileio/sparse-files. Accessed December 8, 2026.",
        "11. PolarStore Authors. Cloud-Native Sparse Block Compression Storage Engine. arXiv preprint. 2025.",
        "12. Bavadiya Y. HatchZip: Cross-Platform In-Place Archive Extractor. GitHub. https://github.com/xevrion/hatchzip. Accessed December 8, 2026.",
    ]
    for r in refs:
        story.append(Paragraph(r, s_ref))

    story.append(Spacer(1, 6))
    story.append(KeepTogether([
        Paragraph("Figure Legends", s_h1),
        Paragraph("Figure 1. Modular software architecture of Unbox showing compile-time code sharing across standalone CLI and Desktop deliverables.", s_meta),
        Paragraph("Figure 2. Observed peak disk footprint across 256 MB comparative benchmarks and 6 real-time environment simulations.", s_meta),
        Paragraph("Figure 3. Linear throughput scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-connection throttle.", s_meta),
        Paragraph("Figure 4. Unbox standalone applications: (a) Desktop Light Mode, (b) Desktop Dark Mode, (c) Remote Entry Picker, and (d) Standalone CLI.", s_meta),
    ]))

    doc.build(story)
    print(f"Built PDF: {pdf_path}")


def _docx_set_borders(table, color="94A3B8"):
    tbl_pr = table._tbl.tblPr
    borders = parse_xml(
        f'<w:tblBorders {nsdecls("w")}>'
        f'<w:top w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'<w:bottom w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'<w:left w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'<w:right w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'<w:insideH w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'<w:insideV w:val="single" w:sz="4" w:space="0" w:color="{color}"/>'
        f'</w:tblBorders>'
    )
    tbl_pr.append(borders)


def _docx_style_cell(cell, text, bold=False, align=WD_ALIGN_PARAGRAPH.LEFT, bg_hex=None, size=8.5, width_in=None):
    if width_in is not None:
        cell.width = Inches(width_in)
    cell.vertical_alignment = WD_ALIGN_VERTICAL.CENTER
    tc_pr = cell._tc.get_or_add_tcPr()
    tc_mar = parse_xml(
        f'<w:tcMar {nsdecls("w")}>'
        f'<w:top w:w="70" w:type="dxa"/><w:bottom w:w="70" w:type="dxa"/>'
        f'<w:left w:w="90" w:type="dxa"/><w:right w:w="90" w:type="dxa"/>'
        f'</w:tcMar>'
    )
    tc_pr.append(tc_mar)
    if bg_hex:
        tc_pr.append(parse_xml(f'<w:shd {nsdecls("w")} w:fill="{bg_hex}"/>'))
    p = cell.paragraphs[0]
    p.alignment = align
    p.paragraph_format.space_before = Pt(0)
    p.paragraph_format.space_after = Pt(0)
    p.paragraph_format.line_spacing = 1.08
    r = p.add_run(str(text))
    r.font.name = "Times New Roman"
    r.font.size = Pt(size)
    r.bold = bold


def _docx_add_table(doc, headers, rows, col_widths, center_cols=None, highlight_last=False, repeat_hdr=False):
    center_cols = center_cols or set()
    tbl = doc.add_table(rows=1 + len(rows), cols=len(headers))
    tbl.alignment = WD_TABLE_ALIGNMENT.CENTER
    tbl.autofit = False
    _docx_set_borders(tbl)

    hdr_row = tbl.rows[0]
    tr_pr = hdr_row._tr.get_or_add_trPr()
    tr_pr.append(OxmlElement("w:cantSplit"))
    if repeat_hdr:
        tr_pr.append(OxmlElement("w:tblHeader"))
    for c_idx, h_text in enumerate(headers):
        al = WD_ALIGN_PARAGRAPH.CENTER if c_idx in center_cols else WD_ALIGN_PARAGRAPH.LEFT
        _docx_style_cell(hdr_row.cells[c_idx], h_text, bold=True, align=al, bg_hex="E8ECF2", size=8.5, width_in=col_widths[c_idx])

    for r_idx, row_vals in enumerate(rows):
        row = tbl.rows[r_idx + 1]
        row._tr.get_or_add_trPr().append(OxmlElement("w:cantSplit"))
        is_last = highlight_last and (r_idx == len(rows) - 1)
        bg = "FDF0F4" if is_last else None
        for c_idx, val in enumerate(row_vals):
            al = WD_ALIGN_PARAGRAPH.CENTER if c_idx in center_cols else WD_ALIGN_PARAGRAPH.LEFT
            _docx_style_cell(row.cells[c_idx], val, bold=is_last, align=al, bg_hex=bg, size=8.2, width_in=col_widths[c_idx])


def _docx_add_runs(doc, segments, space_after=6, size=12, align=WD_ALIGN_PARAGRAPH.JUSTIFY, keep_with_next=False, left_indent=0.0, first_line_indent=0.0, bg_hex=None):
    p = doc.add_paragraph()
    p.alignment = align
    pf = p.paragraph_format
    pf.space_before = Pt(0)
    pf.space_after = Pt(space_after)
    pf.line_spacing = 1.05
    pf.keep_with_next = keep_with_next
    if left_indent:
        pf.left_indent = Inches(left_indent)
    if first_line_indent:
        pf.first_line_indent = Inches(first_line_indent)
    if bg_hex:
        p._p.get_or_add_pPr().append(parse_xml(f'<w:shd {nsdecls("w")} w:val="clear" w:color="auto" w:fill="{bg_hex}"/>'))
    for seg in segments:
        if isinstance(seg, str):
            text, b, it, sup, font_name, sz = seg, False, False, False, "Times New Roman", size
        else:
            text = seg.get("t", "")
            b = seg.get("b", False)
            it = seg.get("i", False)
            sup = seg.get("s", False)
            font_name = seg.get("f", "Times New Roman")
            sz = seg.get("sz", size)
        r = p.add_run(text)
        r.font.name = font_name
        r.font.size = Pt(sz)
        r.bold = b
        r.italic = it
        if sup:
            r.font.superscript = True
    return p


def _docx_add_heading(doc, text, level=1):
    p = doc.add_paragraph()
    pf = p.paragraph_format
    pf.space_before = Pt(12 if level == 1 else 8)
    pf.space_after = Pt(4)
    pf.keep_with_next = True
    r = p.add_run(text)
    r.font.name = "Times New Roman"
    r.font.size = Pt(13 if level == 1 else 12)
    r.bold = True
    return p


def _docx_add_figure(doc, tiff_name, caption_text, width_in=6.35):
    bio = io.BytesIO()
    Image.open(FIG_DIR / tiff_name).save(bio, format="PNG")
    bio.seek(0)
    p_img = doc.add_paragraph()
    p_img.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p_img.paragraph_format.space_before = Pt(6)
    p_img.paragraph_format.space_after = Pt(3)
    p_img.paragraph_format.keep_with_next = True
    p_img.add_run().add_picture(bio, width=Inches(width_in))

    p_cap = _docx_add_runs(
        doc,
        [{"t": caption_text.split(".")[0] + ".", "b": True, "i": True}, {"t": caption_text[len(caption_text.split(".")[0]) + 1:], "i": True}],
        space_after=8, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT
    )
    return p_cap


def build_docx(spe_rows, sim_rows):
    docx_path = SPE_DIR / "Unbox_Wiley_SPE_Manuscript.docx"
    doc = Document()
    for sec in doc.sections:
        sec.page_width = Inches(8.5)
        sec.page_height = Inches(11.0)
        sec.top_margin = Inches(0.9)
        sec.bottom_margin = Inches(0.9)
        sec.left_margin = Inches(1.0)
        sec.right_margin = Inches(1.0)

    normal = doc.styles["Normal"]
    normal.font.name = "Times New Roman"
    normal.font.size = Pt(12)

    # ---- TITLE PAGE ----
    _docx_add_runs(doc, [{"t": "Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker", "b": True, "sz": 16}], space_after=8, size=16, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "Short Running Title: ", "b": True}, "Unbox: Zero-Overhead Streaming and In-Place Archive Extraction"], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "Author: ", "b": True}, "Inbathamizhan S", {"t": "1", "s": True}, "*"], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "Affiliation: ", "b": True}, {"t": "1", "s": True}, "Department of Computer Science and Engineering, Kalasalingam Academy of Research and Education, Virudhunagar, Tamil Nadu, India"], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "ORCID: ", "b": True}, "https://orcid.org/0009-0008-3813-4772"], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "Corresponding Author: ", "b": True}, "Inbathamizhan S | Email: itzz.inba05@gmail.com | Virudhunagar, Tamil Nadu, India"], space_after=8, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)

    _docx_add_heading(doc, "Statements and Declarations", level=2)
    _docx_add_runs(doc, [{"t": "Data Availability Statement: ", "b": True}, "The complete Java 21 source code, unit tests, simulation harness, empirical CSV datasets, and figure generation scripts supporting the findings of this study are openly available on GitHub at https://github.com/itzz-inbathamizhanS/unbox (MIT License)."], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.JUSTIFY)
    _docx_add_runs(doc, [{"t": "Funding Statement: ", "b": True}, "This work received no specific grant from any funding agency in the public, commercial, or not-for-profit sectors."], space_after=4, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)
    _docx_add_runs(doc, [{"t": "Conflict of Interest Disclosure: ", "b": True}, "The author declares no conflict of interest."], space_after=8, size=11, align=WD_ALIGN_PARAGRAPH.LEFT)

    _docx_add_heading(doc, "Practitioner Points", level=2)
    _docx_add_runs(doc, ["1. Unbox eliminates the traditional 2x disk-space penalty by streaming remote ZIP, 7z, and compressed TAR archives directly from HTTP Range requests into CRC32-verified files without storing the container."], space_after=4, size=11)
    _docx_add_runs(doc, ["2. For archives already on disk, Unbox minimizes peak storage using preflight space verification, reverse ZIP tail-truncation, and OS sparse hole-punching (NTFS FSCTL_SET_ZERO_DATA and Linux fallocate)."], space_after=4, size=11)
    _docx_add_runs(doc, ["3. Atomic checkpoints (.unbox-journal) and 16 MB chunk-level staging (.unbox-part) enable crash-safe resumption on unstable connections."], space_after=8, size=11)

    _docx_add_heading(doc, "Abstract", level=1)
    _docx_add_runs(doc, [(
        "Acquiring and unpacking multi-gigabyte archives such as machine learning model checkpoints, scientific datasets, "
        "and software distributions typically follows a two-phase download-then-extract workflow that imposes at least a 2x "
        "peak disk-space penalty: storage must simultaneously accommodate both the downloaded container and its extracted payload. "
        "Existing partial-download ZIP clients operate exclusively over HTTP without local disk reclamation, whereas local "
        "in-place extractors operate strictly offline and require full prior download. We present Unbox, an open-source Java 21 "
        "software system that unifies network zero-archive streaming and filesystem-level in-place reclamation across ZIP, "
        "7z, RAR, TAR variants, and split multi-part archives through independent command-line and desktop applications. "
        "Over HTTP/2, Unbox reads remote ZIP Central Directories via bounded byte-range caching while skipping eager local "
        "header scans, extracts selected entries over continuous and parallel 16 MB range streams, and validates CRC32 "
        "checksums before atomic staging promotion. Locally, Unbox executes preflight space feasibility checks and reclaims "
        "disk blocks incrementally via reverse tail-truncation or 64 KB-aligned kernel sparse hole-punching backed by atomic "
        "crash-recovery journals. Empirical evaluations on Windows 11 NTFS demonstrate that Unbox reduces peak storage on a "
        "256 MB archive from 512.00 MB (2.00x) to 256.00 MB (1.00x) during remote streaming and 287.25 MB (1.12x) during local "
        "in-place extraction, scales linearly from 25.0 Mbps (1 thread) to 200.1 Mbps (8 threads), and indexes a live "
        "208.62 GB remote ZIP archive in approximately 3 seconds while reading only 102.90 KB."
    )], space_after=6, size=12)
    _docx_add_runs(doc, [{"t": "Keywords: ", "b": True}, "streaming decompression; HTTP range requests; sparse files; in-place extraction; archive formats; storage optimization"], space_after=6, size=12, align=WD_ALIGN_PARAGRAPH.LEFT)
    doc.add_page_break()

    # ---- SECTION 1 ----
    _docx_add_heading(doc, "1. Introduction", level=1)
    _docx_add_runs(doc, ["Modern software artifacts, containerized SDKs, genomic repositories, and deep-learning model weights regularly exceed 50 to 200 GB and are packaged in compressed archive formats such as ZIP, 7z, RAR, compressed TAR (.tar.gz, .tar.zst, .tar.xz), or split multi-part volumes (.001). Under conventional download-and-extract workflows, a user downloading a 200 GB archive must reserve 400 GB or more of free disk space until extraction finishes and the original archive is manually deleted. On cloud virtual machines, developer laptops, and shared workstations where storage capacity is tightly provisioned, this 2x storage amplification frequently prevents extraction even when the final payload fits comfortably on disk."])
    _docx_add_runs(doc, ["Addressing this bottleneck requires overcoming two orthogonal structural constraints. First, indexed archive containers such as ZIP", {"t": "1", "s": True}, " and 7z store their authoritative file directories at the end of the byte stream, forcing naive HTTP clients to download the entire archive before discovering file offsets. Second, linear compressed streams such as .tar.gz and solid 7z archives must be decoded sequentially from byte zero, precluding simple tail truncation when reclaiming space from archives already stored locally."])
    _docx_add_runs(doc, ["This paper presents the design, implementation, and empirical evaluation of ", {"t": "Unbox", "b": True}, ", an open-source Java 21 toolkit that eliminates double-storage amplification across both remote acquisition and local extraction workflows. Aligned with practical software systems engineering, Unbox shares a pure-Java core library (unbox-core) across two independent deliverables: a fast console CLI (unbox-cli) and a standalone desktop application (unbox-desktop) featuring an embedded Spring Boot Virtual-Thread queue and Swing/FlatLaf interface."])

    # ---- SECTION 2 ----
    _docx_add_heading(doc, "2. Background and Related Work", level=1)
    _docx_add_runs(doc, ["Archive container layouts dictate whether random access or linear streaming is possible. According to the PKWARE APPNOTE specification,", {"t": "1", "s": True}, " a ZIP container prepends a Local File Header (signature 0x04034b50) to each entry payload and appends a Central Directory (0x02014b50) plus End of Central Directory (EOCD) record at the tail. Standard HTTP/1.1 and HTTP/2 semantics under IETF RFC 9110", {"t": "2", "s": True}, " enable partial byte retrieval via Accept-Ranges, Range, and 206 Partial Content responses, allowing compliant clients to retrieve tail metadata first before fetching individual file ranges."])
    _docx_add_runs(doc, ["Several open-source utilities leverage RFC 9110 Range requests to inspect or selectively extract remote ZIP files, including unzip-http,", {"t": "3", "s": True}, " python-remotezip,", {"t": "4", "s": True}, " zipwire,", {"t": "5", "s": True}, " and unzip-http-go.", {"t": "6", "s": True}, " Forward-only parsers such as stream-unzip", {"t": "7", "s": True}, " and browser extensions such as DirectExtract or StreamSaver.js paired with zip.js avoid persisting the container during browser downloads. However, these tools are restricted strictly to the ZIP format, lack multi-chunk resumable recovery for multi-gigabyte entries, and provide no mechanism to shrink archives already present on local drives. Virtual filesystem tools such as archivemount", {"t": "8", "s": True}, " expose compressed files as read-only FUSE directories, sacrificing native I/O performance and failing to produce real writable output folders."])
    _docx_add_runs(doc, ["In parallel, Rapidgzip", {"t": "9", "s": True}, " demonstrated multi-core DEFLATE decompression and random seeking via speculative block boundary detection and cache prefetching, highlighting both the throughput gains of prefetch caching and the latency cost of uncached random seeks. For local storage reclamation, Windows NTFS/ReFS", {"t": "10", "s": True}, " and Linux POSIX filesystems expose kernel sparse hole-punching primitives (FSCTL_SET_ZERO_DATA and fallocate with FALLOC_FL_PUNCH_HOLE, respectively), widely studied in compressed database storage engines.", {"t": "11", "s": True}, " HatchZip", {"t": "12", "s": True}, " pioneered combining reverse tail truncation, forward hole punching, and atomic journaling for local archives, but operates exclusively offline. Table 1 summarizes how Unbox bridges these previously disconnected capabilities."])

    _docx_add_runs(doc, [{"t": "Table 1.", "b": True, "i": True}, {"t": " Comparison of Unbox against prior archive extraction and decompression tools.", "i": True}], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    _docx_add_table(
        doc,
        ["System / Work", "Remote Stream", "Selective Pick", "Multi-Chunk", "Local Shrink", "Crash Journal", "Supported Formats"],
        [
            ["Standard (7-Zip / unzip)", "No", "No", "No", "No", "No", "All"],
            ["unzip-http / remotezip", "ZIP only", "ZIP only", "No", "No", "No", "ZIP"],
            ["Rapidgzip (HPDC '23)", "No", "Seek .gz", "CPU cores", "No", "No", "Gzip"],
            ["HatchZip", "No", "No", "No", "Yes", "Yes", "ZIP, 7z, RAR, TAR"],
            ["Unbox (This Work)", "Yes", "Yes", "Yes (16 MB)", "Yes", "Yes", "ZIP, 7z, RAR, TAR, Split"],
        ],
        [1.40, 0.78, 0.80, 0.82, 0.76, 0.76, 1.18],
        center_cols={1, 2, 3, 4, 5, 6},
        highlight_last=True,
    )
    doc.add_paragraph().paragraph_format.space_after = Pt(2)

    # ---- SECTION 3 ----
    _docx_add_heading(doc, "3. System Architecture and Implementation", level=1)
    _docx_add_runs(doc, ["Unbox is engineered in Java 21 LTS as a three-module Maven project without runtime service coupling (Figure 1). Both unbox-cli and unbox-desktop embed unbox-core at compile time, avoiding background daemon dependencies or open localhost ports while sharing identical extraction, preflight, and recovery semantics."])
    _docx_add_figure(doc, "fig1_architecture.tiff", "Figure 1. Modular software architecture of Unbox showing compile-time code sharing across standalone CLI and Desktop deliverables.")

    _docx_add_heading(doc, "3.1 Remote Zero-Archive Streaming and Single-Pass Indexing", level=2)
    _docx_add_runs(doc, ["When probing a remote URL, HttpRangeClient issues an HTTP HEAD request followed by a 1-byte GET Range fallback (bytes=0-0) to handle CDNs that omit Accept-Ranges on HEAD responses. Critically, readRange rejects unexpected 200 OK full-body responses when start > 0 and reads strictly via bounded streams, preventing memory exhaustion on misbehaving servers."])
    _docx_add_runs(doc, ["During initial testing against a 208.62 GB (154-entry) remote ZIP container, Apache Commons Compress ZipFile eagerly scanned every Local File Header across the entire file by default, triggering hundreds of unnecessary range requests. Configuring ZipFile with setIgnoreLocalFileHeader(true) over a 256 KB-paged LRU SeekableByteChannel limits directory inspection strictly to the tail Central Directory (102.90 KB total transferred in ~3 seconds). For payload extraction, Unbox resolves the 30-byte Local File Header offset once per selected entry and opens a continuous Range stream (STORED directly or DEFLATED via nowrap InflaterInputStream). STORED entries >= 32 MB are partitioned into resumable 16 MB chunks written concurrently via Virtual Threads into a staging .unbox-part FileChannel."])
    _docx_add_runs(doc, ["Listing 1 shows the core local-header offset resolution routine (formatted in 70-character ASCII lines):"], keep_with_next=True)

    code_lines = [
        "static long resolveDataOffset(HttpRangeClient c, URI u,",
        "                              Map<String, String> hdrs,",
        "                              long lfhOffset) throws Exception {",
        "    byte[] lfh = c.readRange(u, hdrs, lfhOffset, 30);",
        "    ByteBuffer bb = ByteBuffer.wrap(lfh)",
        "                              .order(ByteOrder.LITTLE_ENDIAN);",
        "    int nameLen  = Short.toUnsignedInt(bb.getShort(26));",
        "    int extraLen = Short.toUnsignedInt(bb.getShort(28));",
        "    return lfhOffset + 30L + nameLen + extraLen;",
        "}",
    ]
    for idx, cl in enumerate(code_lines):
        p_c = _docx_add_runs(
            doc, [{"t": cl, "f": "Courier New", "sz": 9.5}],
            space_after=0 if idx < len(code_lines) - 1 else 4,
            size=9.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True, left_indent=0.25, bg_hex="F8FAFC"
        )
        p_c.paragraph_format.line_spacing = 1.05
    _docx_add_runs(doc, [{"t": "Listing 1.", "b": True, "i": True}, {"t": " Single-request Local File Header data-offset calculation in ZipHandler (all lines <= 70 ASCII chars).", "i": True}], space_after=8, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT)

    _docx_add_heading(doc, "3.2 Local In-Place Shrinking and Crash-Safe Journaling", level=2)
    _docx_add_runs(doc, ["Before altering a local archive, PreflightAnalyzer evaluates usable disk space, estimated uncompressed output, largest single entry, and underlying filesystem sparse capability (FileStore.type() checking NTFS/ReFS on Windows and ext4/xfs/btrfs/f2fs/tmpfs on Linux). Based on container structure, Unbox selects one of three shrink strategies:"])
    _docx_add_runs(doc, [{"t": "(1) Reverse Tail-Truncation (ZIP): ", "b": True}, "Entries are sorted in descending order of Local Header offset (tail to front). After each entry finishes streaming and passes CRC32 validation, FileChannel.truncate(localHeaderOffset) reclaims the completed tail immediately. For individual entries larger than 64 MB, mid-entry NTFS sparse holes are also punched."], space_after=4)
    _docx_add_runs(doc, [{"t": "(2) Forward Sparse Hole-Punching (.tar.*, .7z, .rar): ", "b": True}, "ForwardHolePunchingInputStream wraps kernel DeviceIoControl calls (FSCTL_SET_SPARSE + FSCTL_SET_ZERO_DATA aligned to 64 KB clusters via JNA on Windows, or POSIX fallocate on Linux) while preserving a 1 MB safety tail behind the cursor so buffered decompressors never read zeroed blocks."], space_after=4)
    _docx_add_runs(doc, [{"t": "(3) Split Volume Cleanup (.001, .partN.rar): ", "b": True}, "SplitSeekableChannel stitches parts virtually, records all volume paths upfront prior to extraction, and deletes completed leading volumes sequentially as the extraction cursor advances."], space_after=6)
    _docx_add_runs(doc, ["To guarantee crash resilience and data integrity, ExtractionSupport stages every output file in a temporary .unbox-part file, computes CRC32 incrementally, and atomically updates .unbox-journal (via temporary file + ATOMIC_MOVE) only after checksum verification and flush succeed. Transient HTTP/5xx/429 failures trigger up to four exponential-backoff retries."])

    _docx_add_heading(doc, "3.3 Development Methodology and AI Tooling Disclosure", level=2)
    _docx_add_runs(doc, ["In accordance with publishing integrity guidelines, we disclose that an AI coding and editorial assistant (Google Antigravity / Gemini) was used during development to assist with Java boilerplate scaffolding, Swing/FlatLaf layout refinement, Python benchmark charting/PDF formatting scripts, and language polishing. All architectural decisions, experimental executions, unit test suites, live network/NTFS measurements, and scientific claims were directed, inspected, and verified by the human author, who takes full responsibility for the accuracy and integrity of the codebase and manuscript."])

    # ---- SECTION 4 ----
    _docx_add_heading(doc, "4. Results and Empirical Evaluation", level=1)
    _docx_add_runs(doc, ["We evaluated Unbox on Windows 11 (x86_64 NTFS, Oracle JDK 21.0.12.1) across four reproducible test suites: (A) 256 MB comparative workloads comparing Traditional Download+Unzip against Unbox Remote Streaming and Local In-Place Shrinking; (B) multi-connection scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-stream network throttle; (C) six real-time end-to-end simulations including dropout chunk resumption, NTFS cluster accounting via Windows GetCompressedFileSize, and split-volume deletion; and (D) remote directory indexing of an external 208.62 GB archive."])

    _docx_add_runs(doc, [{"t": "Table 2.", "b": True, "i": True}, {"t": " Comparative storage amplification and throughput on 256 MB STORED and DEFLATED archives.", "i": True}], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    t2_rows = []
    for r in spe_rows:
        if r["experiment"].startswith("256MB"):
            t2_rows.append([
                r["experiment"].replace("_", " "), r["mode"], r["archive_mb"], r["output_mb"],
                r["peak_disk_mb"], r["amplification"] + "x", r["time_ms"], r["throughput_mbps"]
            ])
    _docx_add_table(
        doc,
        ["Workload", "Mode", "Archive (MB)", "Output (MB)", "Peak Disk (MB)", "Storage Amp.", "Time (ms)", "Speed (Mbps)"],
        t2_rows,
        [0.95, 1.55, 0.65, 0.65, 0.72, 0.68, 0.62, 0.68],
        center_cols={2, 3, 4, 5, 6, 7},
    )
    _docx_add_figure(doc, "fig2_disk_amplification.tiff", "Figure 2. Observed peak disk footprint across 256 MB comparative benchmarks and 6 real-time environment simulations.")

    _docx_add_runs(doc, ["As shown in Table 2 and Figure 2, Traditional Download+Unzip on the 256 MB STORED dataset required 512.00 MB of peak disk capacity (2.00x amplification). Unbox Remote Stream reduced peak disk consumption to 256.00 MB (1.00x, 50.0% reduction), while Local In-Place Reverse Truncation peaked at 287.25 MB (1.12x, freeing space after every 32 MB shard). On the 256 MB compressible JSONL DEFLATED dataset (0.87 MB compressed archive), Unbox streamed and decompressed all 256.00 MB in 613 ms with 1.00x peak disk and only 0.99 MB total HTTP traffic."])

    _docx_add_runs(doc, [{"t": "Table 3.", "b": True, "i": True}, {"t": " Multi-connection HTTP Range scaling (25 Mbps/stream throttle) and six real-time environment simulations.", "i": True}], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    t3_rows = []
    for r in spe_rows:
        if r["experiment"] == "THREAD_SCALING_128MB":
            t3_rows.append([
                "Thread Scaling: " + r["mode"], r["time_ms"], r["network_mb"] + " MB",
                "256.00 MB", r["peak_disk_mb"] + " MB", r["throughput_mbps"] + " Mbps"
            ])
    for sr in sim_rows:
        t_mb = float(sr["traditional_peak_disk_bytes"]) / (1024 * 1024)
        u_mb = float(sr["unbox_peak_disk_bytes"]) / (1024 * 1024)
        n_mb = float(sr["network_bytes"]) / (1024 * 1024)
        t3_rows.append([
            sr["scenario"], sr["elapsed_ms"], f"{n_mb:.2f} MB",
            f"{t_mb:.2f} MB", f"{u_mb:.2f} MB", sr["proof_note"]
        ])
    _docx_add_table(
        doc,
        ["Simulation Scenario / Concurrency", "Time (ms)", "Network Read", "Traditional Peak", "Unbox Peak", "Verified Outcome"],
        t3_rows,
        [1.65, 0.60, 0.78, 0.82, 0.75, 1.90],
        center_cols={1, 2, 3, 4},
        repeat_hdr=True,
    )
    _docx_add_figure(doc, "fig3_thread_scaling.tiff", "Figure 3. Linear throughput scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-connection throttle.")

    _docx_add_runs(doc, ["Under a 25 Mbps per-connection server throttle (Figure 3), aggregate throughput scaled nearly linearly from 25.0 Mbps (1 thread, 42,979 ms) to 50.0 Mbps (2 threads, 21,484 ms), 96.6 Mbps (4 threads, 11,114 ms), and 200.1 Mbps (8 threads, 5,366 ms). In Simulation 2 (mid-stream dropout on a 48 MB STORED entry), resuming from the persisted .unbox-part and .unbox-journal fetched only 32.00 MB rather than restarting from zero. In Simulation 5 (80 MB .tar.gz), querying live NTFS physical allocation via GetCompressedFileSize verified an 84.56 MB physical peak compared to 160.02 MB traditionally, reclaiming 80.02 MB mid-stream. Figure 4 illustrates both standalone applications in operation."])
    _docx_add_figure(doc, "fig4_user_interfaces.tiff", "Figure 4. Unbox standalone applications: (a) Desktop Light Mode, (b) Desktop Dark Mode, (c) Remote Entry Picker, and (d) Standalone CLI.")

    # ---- SECTION 5, 6, ACK, REFS, LEGENDS ----
    _docx_add_heading(doc, "5. Discussion and Limitations", level=1)
    _docx_add_runs(doc, ["Several operational constraints govern zero-overhead extraction. First, remote random-access indexing for ZIP and 7z requires server support for HTTP 206 Partial Content; when a server ignores Range headers, Unbox falls back cleanly to sequential extraction for ZIP and TAR streams but cannot stream 7z without temporary space. Second, mid-stream sparse hole-punching requires an extent-supporting filesystem (NTFS/ReFS or Linux ext4/xfs/btrfs); PreflightAnalyzer detects exFAT/FAT32 drives and warns users before execution. Third, while RAR4 archives decode natively in Java, proprietary RAR5 containers rely on external 7z or UnRAR executables if present on the host system."])

    _docx_add_heading(doc, "6. Conclusion", level=1)
    _docx_add_runs(doc, ["Unbox demonstrates that combining RFC 9110 HTTP Range streaming, single-pass Central Directory indexing, 16 MB chunked recovery, and OS-level sparse cluster reclamation eliminates the 2x storage amplification inherent to conventional archive workflows. Packaged as independent Java 21 CLI and Desktop deliverables under the MIT license, Unbox provides a practical, crash-safe solution for storage-constrained systems handling multi-gigabyte distributions."])

    _docx_add_heading(doc, "Acknowledgements", level=1)
    _docx_add_runs(doc, ["The author thanks the open-source contributors behind Apache Commons Compress, Picocli, Spring Boot, FlatLaf, and Java Native Access (JNA)."])

    _docx_add_heading(doc, "References", level=1)
    refs = [
        "1. PKWARE Inc. .ZIP File Format Specification (APPNOTE.TXT). https://pkware.cachefly.net/webdocs/casestudies/APPNOTE.TXT. Accessed December 8, 2026.",
        "2. Fielding RT, Nottingham M, Reschke J. HTTP Semantics (RFC 9110). Internet Engineering Task Force (IETF); 2022. doi:10.17487/RFC9110.",
        "3. Pw S. unzip-http: Remote ZIP Extraction via HTTP Range Requests. GitHub. https://github.com/saulpw/unzip-http. Accessed December 8, 2026.",
        "4. gtsystem. python-remotezip: Access ZIP Archives over HTTP Range Requests. GitHub. https://github.com/gtsystem/python-remotezip. Accessed December 8, 2026.",
        "5. Heimes C. zipwire: Async and Sync Remote ZIP Reader. GitHub. https://github.com/tiran/zipwire. Accessed December 8, 2026.",
        "6. unzip-http-go. Lightweight Go CLI for Remote ZIP Extraction. GitHub. https://github.com/unzip-http-go. Accessed December 8, 2026.",
        "7. Chisnall M. stream-unzip: Python Library for Streaming ZIP Decompression. PyPI. https://pypi.org/project/stream-unzip/. Accessed December 8, 2026.",
        "8. Andrejow T, et al. archivemount: FUSE Filesystem for Mounting Archives. Linux FUSE Project; 2020.",
        "9. Knespel M, Brunst H. Rapidgzip: Parallel Decompression and Seeking in Gzip Files Using Cache Prefetching. Proc 32nd ACM Int Symp High-Perform Parallel Distrib Comput (HPDC '23). 2023. doi:10.1145/3588195.3592992.",
        "10. Microsoft Corporation. Sparse Files and FSCTL_SET_ZERO_DATA (Win32 File Management API). Microsoft Learn. https://learn.microsoft.com/en-us/windows/win32/fileio/sparse-files. Accessed December 8, 2026.",
        "11. PolarStore Authors. Cloud-Native Sparse Block Compression Storage Engine. arXiv preprint. 2025.",
        "12. Bavadiya Y. HatchZip: Cross-Platform In-Place Archive Extractor. GitHub. https://github.com/xevrion/hatchzip. Accessed December 8, 2026.",
    ]
    for r in refs:
        _docx_add_runs(doc, [r], space_after=3, size=10.0, align=WD_ALIGN_PARAGRAPH.LEFT, left_indent=0.25, first_line_indent=-0.25)

    _docx_add_heading(doc, "Figure Legends", level=1)
    _docx_add_runs(doc, ["Figure 1. Modular software architecture of Unbox showing compile-time code sharing across standalone CLI and Desktop deliverables."], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    _docx_add_runs(doc, ["Figure 2. Observed peak disk footprint across 256 MB comparative benchmarks and 6 real-time environment simulations."], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    _docx_add_runs(doc, ["Figure 3. Linear throughput scaling across 1, 2, 4, and 8 Virtual Threads under a 25 Mbps per-connection throttle."], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT, keep_with_next=True)
    _docx_add_runs(doc, ["Figure 4. Unbox standalone applications: (a) Desktop Light Mode, (b) Desktop Dark Mode, (c) Remote Entry Picker, and (d) Standalone CLI."], space_after=4, size=10.5, align=WD_ALIGN_PARAGRAPH.LEFT)

    doc.save(str(docx_path))
    print(f"Built DOCX: {docx_path}")


def write_supporting_files():
    cover_letter = """Date: 08 December 2026

Dear Editors-in-Chief and Editorial Board,
Software: Practice and Experience (John Wiley & Sons)

Please consider our manuscript, "Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker," for publication as a Research Article in Software: Practice and Experience.

Alignment with Aims and Scope:
This work falls squarely within the journal's focus on detailed systems accounts, practical software tools, and comparative tool evaluations. Specifically, Unbox resolves the 2x disk-space amplification bottleneck encountered when acquiring or unpacking multi-gigabyte software distributions and research datasets. We detail the protocol, filesystem, and concurrency engineering required to combine RFC 9110 HTTP Range streaming with kernel-level NTFS/Linux sparse hole-punching and atomic crash-safe journaling inside independent Java 21 CLI and Desktop applications.

Declarations:
- This manuscript is original, has not been published previously, and is not under consideration elsewhere.
- We select the standard Subscription (Copyright Transfer Agreement) publishing model (no Open Access APC).
- All source code, benchmark scripts, and evaluation datasets are publicly archived under the MIT License at:
  https://github.com/itzz-inbathamizhanS/unbox

Thank you for your time and consideration.

Sincerely,
Inbathamizhan S
Department of Computer Science and Engineering
Kalasalingam Academy of Research and Education
Virudhunagar, Tamil Nadu, India
Email: itzz.inba05@gmail.com
ORCID: https://orcid.org/0009-0008-3813-4772
GitHub: https://github.com/itzz-inbathamizhanS/unbox
"""
    (SPE_DIR / "Cover_Letter_SPE.txt").write_text(cover_letter, encoding="utf-8")

    # Word (.docx) Cover Letter
    cl_doc = Document()
    for sec in cl_doc.sections:
        sec.page_width = Inches(8.5)
        sec.page_height = Inches(11.0)
        sec.top_margin = Inches(1.0)
        sec.bottom_margin = Inches(1.0)
        sec.left_margin = Inches(1.0)
        sec.right_margin = Inches(1.0)
    cl_paragraphs = [
        ("Date: 08 December 2026", WD_ALIGN_PARAGRAPH.LEFT, 10),
        ("Dear Editors-in-Chief and Editorial Board,\nSoftware: Practice and Experience (John Wiley & Sons)", WD_ALIGN_PARAGRAPH.LEFT, 10),
        ('Please consider our manuscript, "Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker," for publication as a Research Article in Software: Practice and Experience.', WD_ALIGN_PARAGRAPH.JUSTIFY, 8),
        ("Alignment with Aims and Scope: This work falls squarely within the journal's focus on detailed systems accounts, practical software tools, and comparative tool evaluations. Specifically, Unbox resolves the 2x disk-space amplification bottleneck encountered when acquiring or unpacking multi-gigabyte software distributions and research datasets. We detail the protocol, filesystem, and concurrency engineering required to combine RFC 9110 HTTP Range streaming with kernel-level NTFS/Linux sparse hole-punching and atomic crash-safe journaling inside independent Java 21 CLI and Desktop applications.", WD_ALIGN_PARAGRAPH.JUSTIFY, 8),
        ("Declarations:", WD_ALIGN_PARAGRAPH.LEFT, 4),
        ("- This manuscript is original, has not been published previously, and is not under consideration elsewhere.", WD_ALIGN_PARAGRAPH.LEFT, 3),
        ("- We select the standard Subscription (Copyright Transfer Agreement) publishing model (no Open Access APC).", WD_ALIGN_PARAGRAPH.LEFT, 3),
        ("- All source code, benchmark scripts, and evaluation datasets are publicly archived under the MIT License at https://github.com/itzz-inbathamizhanS/unbox.", WD_ALIGN_PARAGRAPH.LEFT, 8),
        ("Thank you for your time and consideration.", WD_ALIGN_PARAGRAPH.LEFT, 10),
        ("Sincerely,\nInbathamizhan S\nDepartment of Computer Science and Engineering\nKalasalingam Academy of Research and Education\nVirudhunagar, Tamil Nadu, India\nEmail: itzz.inba05@gmail.com\nORCID: https://orcid.org/0009-0008-3813-4772\nGitHub: https://github.com/itzz-inbathamizhanS/unbox", WD_ALIGN_PARAGRAPH.LEFT, 0),
    ]
    for txt, aln, sp in cl_paragraphs:
        _docx_add_runs(cl_doc, [txt], space_after=sp, size=12, align=aln)
    cl_doc.save(str(SPE_DIR / "Cover_Letter_SPE.docx"))

    # PDF Cover Letter
    cl_pdf = SimpleDocTemplate(str(SPE_DIR / "Cover_Letter_SPE.pdf"), pagesize=letter, leftMargin=1.0*inch, rightMargin=1.0*inch, topMargin=1.0*inch, bottomMargin=1.0*inch, title="Cover Letter - Wiley SPE")
    styles = getSampleStyleSheet()
    s_cl_l = ParagraphStyle("CLL", parent=styles["Normal"], fontName="Times-Roman", fontSize=12, leading=15, spaceAfter=8, alignment=TA_LEFT)
    s_cl_j = ParagraphStyle("CLJ", parent=s_cl_l, alignment=TA_JUSTIFY)
    cl_story = [
        Paragraph("Date: 08 December 2026", s_cl_l),
        Paragraph("Dear Editors-in-Chief and Editorial Board,<br/><b>Software: Practice and Experience</b> (John Wiley &amp; Sons)", s_cl_l),
        Paragraph('Please consider our manuscript, "Unbox: A Zero-Overhead Streaming Download Extractor and In-Place Archive Unpacker," for publication as a Research Article in <i>Software: Practice and Experience</i>.', s_cl_j),
        Paragraph("<b>Alignment with Aims and Scope:</b> This work falls squarely within the journal's focus on detailed systems accounts, practical software tools, and comparative tool evaluations. Specifically, Unbox resolves the 2x disk-space amplification bottleneck encountered when acquiring or unpacking multi-gigabyte software distributions and research datasets. We detail the protocol, filesystem, and concurrency engineering required to combine RFC 9110 HTTP Range streaming with kernel-level NTFS/Linux sparse hole-punching and atomic crash-safe journaling inside independent Java 21 CLI and Desktop applications.", s_cl_j),
        Paragraph("<b>Declarations:</b>", s_cl_l),
        Paragraph("- This manuscript is original, has not been published previously, and is not under consideration elsewhere.", s_cl_l),
        Paragraph("- We select the standard Subscription (Copyright Transfer Agreement) publishing model (no Open Access APC).", s_cl_l),
        Paragraph("- All source code, benchmark scripts, and evaluation datasets are publicly archived under the MIT License at https://github.com/itzz-inbathamizhanS/unbox.", s_cl_l),
        Paragraph("Thank you for your time and consideration.", s_cl_l),
        Paragraph("Sincerely,<br/><b>Inbathamizhan S</b><br/>Department of Computer Science and Engineering<br/>Kalasalingam Academy of Research and Education<br/>Virudhunagar, Tamil Nadu, India<br/>Email: itzz.inba05@gmail.com | ORCID: https://orcid.org/0009-0008-3813-4772<br/>GitHub: https://github.com/itzz-inbathamizhanS/unbox", s_cl_l),
    ]
    cl_pdf.build(cl_story)

    checklist = """# Wiley *Software: Practice and Experience* Submission Checklist

Submit at: **https://authors.wiley.com/journal/SPE**

## 1. Manuscript & Supporting Files Ready Here
- [x] **Main Manuscript (MS Word `.docx` — embedded tables & figures):** `paper/wiley_spe/Unbox_Wiley_SPE_Manuscript.docx`
- [x] **Main Manuscript (PDF):** `paper/wiley_spe/Unbox_Wiley_SPE_Manuscript.pdf`
- [x] **Cover Letter (Word & PDF):** `paper/wiley_spe/Cover_Letter_SPE.docx` and `paper/wiley_spe/Cover_Letter_SPE.pdf`
- [x] **LaTeX Source (Revision stage):** `paper/wiley_spe/unbox_spe_manuscript.tex`
- [x] **High-DPI Figures (Revision stage):** `paper/wiley_spe/figures/fig1_architecture.tiff` (600 DPI), `fig2_disk_amplification.tiff` (600 DPI), `fig3_thread_scaling.tiff` (600 DPI), `fig4_user_interfaces.tiff` (300 DPI).

## 2. Quick Steps Before Clicking Submit
1. **Author Metadata Complete:** `Inbathamizhan S`, `Department of Computer Science and Engineering, Kalasalingam Academy of Research and Education, Virudhunagar, Tamil Nadu, India`, `itzz.inba05@gmail.com`, and `https://orcid.org/0009-0008-3813-4772` are embedded cleanly on the Title Page and Cover Letter.
2. **Download & fill the mandatory SPE Topic & Scope Form:**
   - Download from Wiley's Author Guidelines: `SPE_Submission_Topic_and_Scope_Form_v3-1795422718570.docx`
   - Upload it using the file designation **"Submission Topic and Scope Form"** (mandatory for peer review!).
3. *(Recommended for Data Sharing policy)* Create a `v0.1.0` Release on GitHub and link **Zenodo** to mint a permanent DOI for `itzz-inbathamizhanS/unbox`.
4. **Keep cost at $0:** Do **NOT** select Open Access / `OnlineOpen` unless your institution covers it via ONOS—select the standard **Subscription / Copyright Transfer Agreement (CTA)** option (page charges: **$0**).
"""
    (SPE_DIR / "SUBMISSION_CHECKLIST.md").write_text(checklist, encoding="utf-8")


if __name__ == "__main__":
    spe_rows, sim_rows = generate_figures()
    build_pdf(spe_rows, sim_rows)
    build_docx(spe_rows, sim_rows)
    write_supporting_files()
