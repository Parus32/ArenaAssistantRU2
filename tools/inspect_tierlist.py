import re
from bs4 import BeautifulSoup

with open("/tmp/heartharena.html", encoding="utf-8") as f:
    soup = BeautifulSoup(f.read(), "html.parser")

print("HEADINGS:")
for tag in soup.find_all(["h1", "h2", "h3", "h4"]):
    value = tag.get_text(" ", strip=True)
    if value:
        print(tag.name, tag.get("class"), value[:120])

print("SCORE-LIKE LIST ITEMS:")
count = 0
for tag in soup.find_all(["li", "tr", "div"]):
    value = tag.get_text(" | ", strip=True)
    if re.search(r"\b\d{1,3}(?:\.\d+)?\b", value) and len(value) < 180 and len(value) > 5:
        print(tag.name, tag.get("class"), value[:180])
        count += 1
        if count >= 45:
            break
