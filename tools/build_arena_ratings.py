import json
import re
import sys
from bs4 import BeautifulSoup

source, destination = sys.argv[1], sys.argv[2]
with open(source, encoding="utf-8") as f:
    soup = BeautifulSoup(f.read(), "html.parser")

class_slugs = {
    "death-knight", "demon-hunter", "druid", "hunter", "mage",
    "paladin", "priest", "rogue", "shaman", "warlock", "warrior", "any"
}
ratings = {}
for tier_box in soup.select("li.tier"):
    heading = tier_box.find_previous("h2")
    if not heading:
        continue
    classes = heading.get("class") or []
    slug = next((value for value in classes if value in class_slugs), None)
    if not slug:
        continue
    class_scores = ratings.setdefault(slug, {})
    for entry in tier_box.select("ol li"):
        raw = entry.get_text(" ", strip=True)
        match = re.search(r"(\\d{1,3}(?:\\.\\d+)?)\\s*(?:[↑↓])?$", raw)
        if not match:
            continue
        name = raw[:match.start()].strip()
        name = re.sub(r"\\s+(?:Новый|New)$", "", name, flags=re.IGNORECASE).strip()
        name = name.replace("\\xa0", " ").strip()
        if name:
            class_scores[name] = float(match.group(1))

if not ratings:
    raise SystemExit("HearthArena page parsed, but no card scores were found")
with open(destination, "w", encoding="utf-8") as f:
    json.dump(ratings, f, ensure_ascii=False, separators=(",", ":"))
print("Arena rating classes:", len(ratings), "cards:", sum(map(len, ratings.values())))
for key in sorted(ratings):
    print(key, len(ratings[key]))
