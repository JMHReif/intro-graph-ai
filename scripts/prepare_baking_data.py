#!/usr/bin/env python3
"""
One-time prep step: turn the Wikibooks Cookbook dump into the CSV files in import/.

    python3 scripts/prepare_baking_data.py --list-categories     # see what is in the dump
    python3 scripts/prepare_baking_data.py                       # baking recipes -> import/*.csv
    python3 scripts/prepare_baking_data.py --fetch-titles        # also look up real recipe titles (see below)

Source:  https://huggingface.co/datasets/gossminn/wikibooks-cookbook  (recipes_parsed.json, CC BY-SA 4.0)
Needs:   Python 3.8+, standard library only.

What it does
  1. Downloads recipes_parsed.json into .cache/ (or reads --input).
  2. Keeps the recipes whose Wikibooks category is a baking category (cake, cookie, bread, pie, ...).
  3. Splits each recipe into summary, ingredient lines and directions, and parses ingredient lines into
     quantity / unit / name.
  4. Finds baking techniques (kneading, folding, creaming, ...) by keyword in the directions.
  5. Writes the node and relationship CSVs the Java loader (and Aura's import tool) read.

The parsing is heuristic, because Wikibooks recipes are free text. The script prints a report at the end
(counts, top ingredients, ingredient lines it could not parse) so you can check the result before loading.
The CSVs are plain files: you can open and fix them by hand.

The hand-written import/3b_substitutions.csv is never touched by this script.
"""
import argparse
import collections
import csv
import html
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

DATASET_URL = "https://huggingface.co/datasets/gossminn/wikibooks-cookbook/resolve/main/"
JSON_NAME = "recipes_parsed.json"

# Wikibooks categories (name before " recipes") that we call baking. Override with --categories.
DEFAULT_BAKING = [
    "cake", "cookie", "bread", "pie", "pastry", "muffin", "biscuit", "brownie", "cupcake", "scone",
    "tart", "quick bread", "flatbread", "cracker", "doughnut", "bagel", "bun", "roll", "pretzel",
    "cheesecake", "pizza",
]

# ---------------------------------------------------------------------------------------------
# Ingredient parsing
# ---------------------------------------------------------------------------------------------

FRACTIONS = {"¼": 0.25, "½": 0.5, "¾": 0.75, "⅓": 1 / 3, "⅔": 2 / 3, "⅛": 0.125, "⅜": 0.375, "⅝": 0.625}
_FR = "".join(FRACTIONS)
_NUM = r"(?:\d+\s+\d+/\d+|\d+/\d+|\d+(?:\.\d+)?\s*[" + _FR + r"]?|[" + _FR + r"])"
QTY_RE = re.compile(r"^\s*(" + _NUM + r")(?:\s*(?:-|–|—|\s+to\s+)\s*(" + _NUM + r"))?\s*", re.I)

UNITS = {
    "cup": "cup", "cups": "cup", "c": "cup",
    "tbsp": "tbsp", "tablespoon": "tbsp", "tablespoons": "tbsp", "tbs": "tbsp", "tbl": "tbsp",
    "tsp": "tsp", "teaspoon": "tsp", "teaspoons": "tsp",
    "oz": "oz", "ounce": "oz", "ounces": "oz",
    "lb": "lb", "lbs": "lb", "pound": "lb", "pounds": "lb",
    "g": "g", "gram": "g", "grams": "g", "kg": "kg", "kilogram": "kg", "kilograms": "kg",
    "ml": "ml", "milliliter": "ml", "milliliters": "ml", "l": "l", "liter": "l", "liters": "l", "litre": "l",
    "pinch": "pinch", "dash": "dash", "stick": "stick", "sticks": "stick", "clove": "clove", "cloves": "clove",
    "can": "can", "cans": "can", "package": "package", "packages": "package", "pkg": "package",
    "packet": "packet", "packets": "packet", "slice": "slice", "slices": "slice",
    "pint": "pint", "pints": "pint", "quart": "quart", "quarts": "quart", "gallon": "gallon",
}

# Words dropped from the front of an ingredient name so "large eggs" and "eggs" are the same ingredient.
DESCRIPTORS = {
    "large", "small", "medium", "big", "fresh", "freshly", "ripe", "softened", "melted", "chopped", "minced",
    "sifted", "heaping", "scant", "level", "cold", "warm", "hot", "lukewarm", "room-temperature", "whole",
    "finely", "coarsely", "roughly", "good", "quality", "unsalted", "salted", "organic", "extra",
}
KEEP_S = {"molasses", "hummus", "asparagus", "couscous", "swiss", "grits", "oats", "lemongrass", "watercress",
          "citrus", "bass", "brussels", "chickpeas", "lentils", "peas"}

# Rough "family" of an ingredient: ("all-purpose flour" -> flour). First keyword found wins, so order matters.
FAMILY_KEYWORDS = [
    ("peanut butter", "peanut butter"), ("buttermilk", "buttermilk"), ("cream of tartar", "cream of tartar"),
    ("baking powder", "baking powder"), ("baking soda", "baking soda"), ("cream cheese", "cream cheese"),
    ("sour cream", "sour cream"), ("flour", "flour"), ("sugar", "sugar"), ("butter", "butter"),
    ("margarine", "margarine"), ("shortening", "shortening"), ("egg", "egg"), ("milk", "milk"),
    ("cream", "cream"), ("cheese", "cheese"), ("yeast", "yeast"), ("salt", "salt"), ("oil", "oil"),
    ("chocolate", "chocolate"), ("cocoa", "cocoa"), ("vanilla", "vanilla"), ("cinnamon", "cinnamon"),
    ("honey", "honey"), ("syrup", "syrup"), ("water", "water"), ("yogurt", "yogurt"),
    ("almond", "nut"), ("walnut", "nut"), ("pecan", "nut"), ("hazelnut", "nut"), ("pistachio", "nut"),
    ("cashew", "nut"), ("raisin", "dried fruit"), ("currant", "dried fruit"), ("apricot", "dried fruit"),
    ("apple", "apple"), ("banana", "banana"), ("lemon", "lemon"), ("orange", "orange"),
]

# ---------------------------------------------------------------------------------------------
# Techniques (found by keyword in the directions)
# ---------------------------------------------------------------------------------------------

TECHNIQUES = {
    "creaming": (r"\bcream(?:ed|ing)?\b.{0,40}\b(?:butter|sugar|shortening|margarine)\b",
                 "Beating butter and sugar together until light and fluffy."),
    "kneading": (r"\bknead", "Working dough by hand or machine to develop gluten."),
    "proofing": (r"\b(?:proof(?:ing)?|let (?:it |the dough )?rise|rise until|rising|ferment)",
                 "Letting yeast dough rest and rise before baking."),
    "folding": (r"\bfold(?:ed|ing)?\b", "Gently combining a light mixture into a heavier one without deflating it."),
    "whisking": (r"\bwhisk", "Mixing with a whisk to combine or add air."),
    "beating": (r"\bbeat(?:en|ing)?\b", "Vigorously mixing to combine or aerate."),
    "sifting": (r"\bsift", "Passing dry ingredients through a sieve to aerate and remove lumps."),
    "rolling out": (r"\broll(?:ed|ing)? (?:out|the dough)", "Flattening dough with a rolling pin."),
    "shaping": (r"\bshap(?:e|ed|ing)\b", "Forming dough or batter into its final shape."),
    "greasing the pan": (r"\b(?:grease|greased|oil the pan|line (?:the|a|an) (?:pan|tin|tray|sheet|dish))",
                         "Preparing the pan so the bake releases cleanly."),
    "preheating": (r"\bpreheat", "Bringing the oven to temperature before baking."),
    "baking": (r"\bbake[ds]?\b", "Cooking with dry oven heat."),
    "melting": (r"\bmelt(?:ed|ing)?\b", "Melting butter, chocolate or sugar before mixing."),
    "glazing and icing": (r"\b(?:glaze|glazing|frost(?:ing)?|icing)\b", "Finishing a bake with a glaze, icing or frosting."),
    "cooling": (r"\bcool(?:ed|ing)?\b.{0,25}\b(?:rack|completely|before|on|for|in)\b", "Letting a bake cool before cutting or finishing."),
}

# ---------------------------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------------------------


def to_number(text):
    """'1 1/2' -> 1.5, '3/4' -> .75, '2½' -> 2.5, '2' -> 2.0."""
    text = text.strip()
    total = 0.0
    for ch in FRACTIONS:
        if ch in text:
            total += FRACTIONS[ch]
            text = text.replace(ch, " ")
    for part in text.split():
        if "/" in part:
            n, d = part.split("/", 1)
            total += float(n) / float(d)
        else:
            total += float(part)
    return total


def clean_text(text):
    text = html.unescape(text or "")
    text = re.sub(r"\[\s*\d+\s*\]", "", text)         # [1] citations
    text = re.sub(r"\[edit\]", "", text, flags=re.I)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def is_junk_line(text):
    low = text.lower()
    return ("template:" in low or "nutritionsummary" in low or low in ("contents", "navigation menu")
            or low.startswith("category:"))


def singular(word):
    if word in KEEP_S or len(word) <= 3 or word.endswith("ss") or word.endswith("us"):
        return word
    if word.endswith("ies"):
        return word[:-3] + "y"
    if word.endswith("oes"):
        return word[:-2]
    if word.endswith("s"):
        return word[:-1]
    return word


def normalize_name(name):
    name = name.lower()
    name = re.sub(r"\([^)]*\)", " ", name)
    name = name.split(",")[0]
    name = re.sub(r"\b(?:to taste|as needed|for (?:the )?\w+|optional)\b.*$", "", name)
    name = re.sub(r"[^a-z0-9\s'\-]", " ", name)
    words = [w for w in name.split() if w]
    while words and words[0] in ("of", "a", "an", "the", "some"):
        words.pop(0)
    while len(words) > 1 and words[0] in DESCRIPTORS:
        words.pop(0)
    if not words:
        return ""
    words[-1] = singular(words[-1])
    return " ".join(words)


def parse_ingredient(line):
    """Return dict(raw, quantity, unit, name) or None if the line does not look like an ingredient."""
    raw = clean_text(line)
    if not raw or raw.endswith(":") or not re.search(r"[A-Za-z]", raw) or len(raw) > 140:
        return None
    if raw.lower() in ("ingredient", "ingredients", "optional", "for the dough", "for the filling"):
        return None                                      # a heading that landed in the list
    rest = raw
    quantity = None
    m = QTY_RE.match(rest)
    if m:
        quantity = to_number(m.group(1))
        rest = rest[m.end():]
    unit = ""
    m = re.match(r"^([A-Za-z]+)\.?\s+", rest + " ")
    if m and m.group(1).lower() in UNITS:
        unit = UNITS[m.group(1).lower()]
        rest = rest[m.end():] if m.end() <= len(rest) else ""
    rest = re.sub(r"^\([^)]*\)\s*", "", rest)           # "(120 g / 3 ea.)" right after the unit
    rest = re.sub(r"^(?:of)\s+", "", rest, flags=re.I)
    name = normalize_name(rest)
    if not name or len(name) > 60 or len(name.split()) > 6:
        return None
    return {"raw": raw, "quantity": quantity, "unit": unit, "name": name}


def family_of(name):
    for keyword, family in FAMILY_KEYWORDS:
        if re.search(r"\b" + re.escape(keyword) + r"\b", name):
            return None if family == name else family
    return None


def parse_minutes(text):
    """'Prep: 20 minutesBaking: 60 minutes' -> 80, '1 hour 30 minutes' -> 90, '30–40 minutes' -> 40."""
    if not text:
        return None
    total = 0.0
    found = False
    for m in re.finditer(r"(\d+(?:\.\d+)?)(?:\s*[–\-]\s*(\d+(?:\.\d+)?))?\s*(hours?|hrs?|minutes?|mins?)", text, re.I):
        value = float(m.group(2) or m.group(1))
        total += value * 60 if m.group(3).lower().startswith("h") else value
        found = True
    return int(round(total)) if found else None


def category_of(infobox):
    """'/wiki/Category:Cake_recipes' -> 'Cake'. Handles the redlink form too."""
    value = (infobox or {}).get("category")
    if not value:
        return None
    m = re.search(r"Category:([^&]+)", value)
    if not m:
        return None
    name = urllib.parse.unquote(m.group(1)).replace("_", " ")
    name = re.sub(r"\s+recipes?$", "", name, flags=re.I).strip()
    return name[:1].upper() + name[1:] if name else None


def slug_id(filename):
    return re.sub(r"\.html?$", "", os.path.basename(filename or ""))


# ---------------------------------------------------------------------------------------------
# Loading and splitting
# ---------------------------------------------------------------------------------------------


def download(name, cache_dir):
    os.makedirs(cache_dir, exist_ok=True)
    target = os.path.join(cache_dir, name.replace("/", "_"))
    if os.path.exists(target) and os.path.getsize(target) > 0:
        return target
    url = DATASET_URL + name
    print("Downloading " + url)
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "intro-graph-ai-prep/1.0"})
        with urllib.request.urlopen(req, timeout=120) as resp, open(target + ".part", "wb") as out:
            while True:
                chunk = resp.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
        os.replace(target + ".part", target)
    except (urllib.error.URLError, OSError) as e:
        sys.exit("Could not download %s (%s).\nDownload it in a browser from\n  %s\nand run again with --input <path>."
                 % (name, e, url))
    return target


def load_records(path):
    """Return a list of (id, recipe_data, extra) from recipes_parsed.json, whatever its exact shape."""
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    records = []
    if isinstance(data, dict):
        items = [{"filename": k, "recipe_data": v} for k, v in data.items()]
    else:
        items = data
    for i, item in enumerate(items):
        if not isinstance(item, dict):
            continue
        rd = item.get("recipe_data", item)
        if not isinstance(rd, dict):
            continue
        filename = item.get("filename") or rd.get("filename") or "recipe_%05d" % i
        records.append((slug_id(filename), filename, rd, item))
    return records


def split_lines(recipe_data):
    """Split text_lines into (summary, ingredient lines, direction lines)."""
    summary = ""
    ingredients, directions = [], []
    for line in recipe_data.get("text_lines") or []:
        text = clean_text(line.get("text"))
        if not text or is_junk_line(text):
            continue
        section = (line.get("section") or "").lower()
        ltype = (line.get("line_type") or "").lower()
        if "ingredient" in section:
            if ltype in ("ul", "li", "ol"):
                ingredients.append(text)
            continue
        if not summary and ltype == "p" and not section:
            summary = text
            continue
        directions.append(text)
    return summary, ingredients, directions


def guess_title(summary, record, item):
    """Prefer an explicit title field, else the subject of the first sentence."""
    for source in (record, item):
        for key in ("title", "name", "page_title", "page"):
            value = source.get(key) if isinstance(source, dict) else None
            if isinstance(value, str) and value.strip():
                return clean_text(value), "dump"
    m = re.match(r"^(.{3,70}?)\s+(?:is|are|was|were|makes|make|has|have|can be|refers)\b", summary or "")
    if m:
        subject = m.group(1).strip().strip('"')
        subject = re.sub(r"^(?:the|a|an)\s+", "", subject, flags=re.I)
        if subject.lower() not in ("this", "these", "it", "here", "there") and len(subject.split()) <= 7:
            return subject[:1].upper() + subject[1:], "inferred"
    return "", "missing"


def fetch_title(filename, cache_dir):
    """Read the real page title (and canonical URL) from the recipe's HTML file in the dataset repo."""
    path = download(filename if filename.startswith("recipes/") else "recipes/" + filename, os.path.join(cache_dir, "html"))
    with open(path, encoding="utf-8", errors="replace") as f:
        page = f.read()
    title = ""
    m = re.search(r"<title>(.*?)</title>", page, re.S | re.I)
    if m:
        title = clean_text(m.group(1))
        title = re.sub(r"\s+[-–—]\s+Wikibooks.*$", "", title)
        title = re.sub(r"^Cookbook:\s*", "", title)
    url = ""
    m = re.search(r'<link[^>]+rel="canonical"[^>]+href="([^"]+)"', page, re.I)
    if m:
        url = m.group(1)
    return title, url


def find_techniques(text):
    return [name for name, (pattern, _) in TECHNIQUES.items() if re.search(pattern, text, re.I | re.S)]


# ---------------------------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------------------------


def write_csv(path, header, rows):
    with open(path, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(header)
        w.writerows(rows)
    print("  wrote %-26s %5d rows" % (os.path.basename(path), len(rows)))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--input", help="path to recipes_parsed.json (default: download it)")
    ap.add_argument("--out", default="import", help="output folder (default: import)")
    ap.add_argument("--cache", default=".cache", help="download cache folder (default: .cache, git-ignored)")
    ap.add_argument("--categories", help="comma-separated Wikibooks categories to keep (default: baking set)")
    ap.add_argument("--list-categories", action="store_true", help="print every category with its recipe count and exit")
    ap.add_argument("--limit", type=int, help="keep at most N recipes (handy for a quick test)")
    ap.add_argument("--min-ingredients", type=int, default=3, help="drop recipes with fewer parsed ingredients (default: 3)")
    ap.add_argument("--fetch-titles", action="store_true",
                    help="download each kept recipe's HTML page to read its real title and URL (slower; one request per recipe)")
    args = ap.parse_args()

    path = args.input or download(JSON_NAME, args.cache)
    records = load_records(path)
    print("Read %d recipes from %s" % (len(records), path))

    counts = collections.Counter(category_of(rd.get("infobox")) or "(none)" for _, _, rd, _ in records)
    if args.list_categories:
        for name, n in counts.most_common():
            print("%5d  %s" % (n, name))
        return

    wanted = [c.strip().lower() for c in (args.categories.split(",") if args.categories else DEFAULT_BAKING) if c.strip()]
    keep = []
    for rid, filename, rd, item in records:
        cat = category_of(rd.get("infobox"))
        if cat and cat.lower() in wanted:
            keep.append((rid, filename, rd, item, cat))
    print("Keeping %d recipes in categories: %s" % (len(keep), ", ".join(sorted({k[4] for k in keep}))))
    if not keep:
        sys.exit("No recipes matched. Run with --list-categories and pass --categories to choose.")

    recipes, categories, uses_rows, tech_rows = [], collections.OrderedDict(), [], []
    ingredient_names = collections.Counter()
    unparsed = []
    title_sources = collections.Counter()
    techniques_used = collections.Counter()
    seen_ids = set()

    for rid, filename, rd, item, cat in keep:
        if args.limit and len(recipes) >= args.limit:
            break
        if rid in seen_ids:
            continue
        summary, ing_lines, direction_lines = split_lines(rd)
        parsed = {}
        for line in ing_lines:
            p = parse_ingredient(line)
            if p is None:
                unparsed.append(line)
                continue
            if p["name"] in parsed:                     # same ingredient twice (batter + frosting): keep the first amount
                parsed[p["name"]]["raw"] += " | " + p["raw"]
            else:
                parsed[p["name"]] = p
        if len(parsed) < args.min_ingredients:
            continue
        seen_ids.add(rid)

        title, source = guess_title(summary, rd, item)
        url = ""
        if args.fetch_titles:
            try:
                fetched, url = fetch_title(filename, args.cache)
                if fetched:
                    title, source = fetched, "page"
                time.sleep(0.1)
            except SystemExit:
                print("  (could not fetch the page for %s; using the inferred title)" % rid)
        if not title:
            title = "%s recipe %s" % (cat, rid.split("_", 1)[-1])
        title_sources[source] += 1

        infobox = rd.get("infobox") or {}
        directions = " ".join(direction_lines)[:4000]
        found = find_techniques(directions)
        recipes.append([
            rid, title, source, url,
            infobox.get("difficulty") if infobox.get("difficulty") is not None else "",
            clean_text(str(infobox.get("servings") or "")),
            clean_text(str(infobox.get("time") or "")),
            parse_minutes(str(infobox.get("time") or "")) or "",
            summary, "; ".join(p["raw"] for p in parsed.values()), directions,
        ])
        categories[cat] = True
        for name, p in parsed.items():
            ingredient_names[name] += 1
            uses_rows.append([rid, name,
                              "" if p["quantity"] is None else ("%g" % p["quantity"]), p["unit"], p["raw"]])
        for t in found:
            tech_rows.append([rid, t])
            techniques_used[t] += 1

    os.makedirs(args.out, exist_ok=True)
    print("Writing CSV files to %s/" % args.out)
    families = {name: family_of(name) for name in ingredient_names}
    family_names = {f for f in families.values() if f}
    # Names in the hand-written substitutions file are ingredients too, so Aura's import tool finds both ends.
    substitution_names = set()
    subs_path = os.path.join(args.out, "3b_substitutions.csv")
    if os.path.exists(subs_path):
        with open(subs_path, encoding="utf-8", newline="") as f:
            for row in csv.DictReader(f):
                substitution_names.update(v.strip() for k, v in row.items() if k in ("ingredient", "substitute") and v)
    all_ingredients = sorted(set(ingredient_names) | family_names | substitution_names)

    write_csv(os.path.join(args.out, "1a_categories.csv"), ["name"], [[c] for c in categories])
    write_csv(os.path.join(args.out, "1b_techniques.csv"), ["name", "description"],
              [[t, TECHNIQUES[t][1]] for t in TECHNIQUES if t in techniques_used])
    write_csv(os.path.join(args.out, "1c_ingredients.csv"), ["name"], [[n] for n in all_ingredients])
    write_csv(os.path.join(args.out, "2a_recipes.csv"),
              ["id", "title", "titleSource", "url", "difficulty", "servings", "time", "totalMinutes",
               "summary", "ingredients", "directions"], recipes)
    cat_by_id = {k[0]: k[4] for k in keep}
    write_csv(os.path.join(args.out, "2b_in_category.csv"), ["recipeId", "categoryName"],
              [[r[0], cat_by_id[r[0]]] for r in recipes])
    write_csv(os.path.join(args.out, "2c_uses.csv"), ["recipeId", "ingredientName", "quantity", "unit", "raw"], uses_rows)
    write_csv(os.path.join(args.out, "2d_uses_technique.csv"), ["recipeId", "techniqueName"], tech_rows)
    write_csv(os.path.join(args.out, "3a_variant_of.csv"), ["ingredientName", "familyName"],
              [[n, f] for n, f in sorted(families.items()) if f])

    # ---- report -------------------------------------------------------------------------------
    print("\nReport")
    print("  recipes: %d   ingredients: %d   ingredient lines: %d   avg per recipe: %.1f"
          % (len(recipes), len(all_ingredients), len(uses_rows), len(uses_rows) / max(1, len(recipes))))
    print("  titles: " + ", ".join("%s=%d" % kv for kv in title_sources.items())
          + ("   (re-run with --fetch-titles for real titles)" if title_sources.get("page", 0) == 0 else ""))
    print("  recipes per category: " + ", ".join("%s=%d" % kv for kv in
                                                  collections.Counter(cat_by_id[r[0]] for r in recipes).most_common()))
    print("  top ingredients: " + ", ".join("%s (%d)" % kv for kv in ingredient_names.most_common(15)))
    print("  techniques: " + ", ".join("%s (%d)" % kv for kv in techniques_used.most_common()))
    print("  ingredient lines not parsed: %d" % len(unparsed))
    for line in unparsed[:8]:
        print("     - " + line[:100])
    no_ing = [r for r in keep if r[0] not in seen_ids]
    print("  skipped (fewer than %d parsed ingredients): %d" % (args.min_ingredients, len(no_ing)))


if __name__ == "__main__":
    main()
