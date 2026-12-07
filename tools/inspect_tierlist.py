from bs4 import BeautifulSoup

with open("/tmp/heartharena.html", encoding="utf-8") as f:
    soup = BeautifulSoup(f.read(), "html.parser")

for class_id in ["mage", "druid", "Death Knight", "death-knight", "Общие"]:
    section = soup.find(id=class_id)
    print("SECTION", class_id, bool(section))
    if section:
        print("SECTION TAG", section.name, section.get("class"))
        print("SECTION HEAD", section.find(["h1", "h2", "h3"]).get_text(" ", strip=True) if section.find(["h1", "h2", "h3"]) else "")
        tier = section.select_one(".tier.great")
        print("TIER", bool(tier), tier.get("class") if tier else None)
        if tier:
            print("TIER TEXT", tier.get_text(" | ", strip=True)[:500])
            dt = tier.select_one("ol dt")
            if dt:
                print("DT", dt.prettify()[:1500])
                print("DT PARENT", dt.parent.prettify()[:2500])
                print("DT GRANDPARENT", dt.parent.parent.prettify()[:3500])
        break
