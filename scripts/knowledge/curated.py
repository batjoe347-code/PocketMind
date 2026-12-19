# Curated, queryable PocketMind Knowledge entries (keyless, HTTPS, JSON).
# Placeholders: {q} url-encoded query, {lang} language code, {MM}/{DD} today's month/day.
# Parsing hint paths are dot-separated ("a.b.0.c"); "" = response root; "." = the item itself.
# url may be a field path or a template with {field.path} placeholders.
E = []
def e(id, name, topics, url, items, title, snippet="", link="", date="", rate=30, license="see provider terms", q=True, headers=None):
    E.append(dict(id=id, name=name, kind="template", topics=topics, url=url, items=items, title=title,
                  snippet=snippet, link=link, date=date, rate_per_min=rate, license=license, needs_query=q,
                  headers=headers or {}, verified=False))

def b(id, name, topics, license):
    E.append(dict(id=id, name=name, kind="builtin", topics=topics, license=license, verified=True))

# Built-in sources (Kotlin implementations, verified in v0.1/v0.2)
b("wikipedia", "Wikipedia (any language)", ["encyclopedia","general","history","people","places","science"], "CC BY-SA 4.0")
b("wikidata", "Wikidata", ["entities","ids","people","places","facts","numbers"], "CC0")
b("wiktionary", "Wiktionary", ["dictionary","language","words","definitions","etymology"], "CC BY-SA")
b("nominatim", "OpenStreetMap Nominatim", ["geography","places","addresses","maps"], "ODbL")
b("openalex", "OpenAlex", ["academic","research","papers","science","citations"], "CC0")
b("arxiv", "arXiv", ["academic","physics","math","computer science","preprints"], "arXiv terms; metadata CC0")
b("crossref", "Crossref", ["academic","doi","papers","journals"], "metadata facts, no restrictions")
b("openlibrary", "Open Library", ["books","literature","authors","isbn"], "CC0 / Internet Archive terms")
b("nvd", "NVD (CVE)", ["security","vulnerabilities","cve","cvss"], "US public domain")
b("cisa_kev", "CISA Known Exploited Vulnerabilities", ["security","exploited","cve"], "US public domain")
b("osv", "OSV", ["security","open source","packages","vulnerabilities"], "CC BY 4.0")
b("mitre_attack", "MITRE ATT&CK", ["security","attacker","techniques","threat"], "MITRE ATT&CK terms of use")
b("mitre_atlas", "MITRE ATLAS", ["security","ai","machine learning","attacks"], "Apache-2.0")
b("weather", "Open-Meteo weather (geocode + forecast)", ["weather","forecast","temperature","rain","wind","climate"], "CC BY 4.0 (Open-Meteo)")
b("stocks", "Stock quotes + price history", ["finance", "stocks", "markets", "money", "investing", "prices", "charts", "etf", "index"], "Yahoo Finance public data")  # v0.4 money + markets
b("company_profile", "Company profiles", ["finance", "companies", "stocks", "business", "markets"], "SEC EDGAR public domain; Yahoo Finance public data")  # v0.4 money + markets
b("sec_edgar", "SEC EDGAR filings + earnings", ["finance", "earnings", "filings", "sec", "companies", "stocks", "revenue", "accounting"], "Public domain (US government)")  # v0.4 money + markets
b("market_news", "Market news", ["finance", "news", "stocks", "markets", "business", "economy"], "Publisher headlines via Yahoo Finance search")  # v0.4 money + markets
b("crypto", "Crypto prices + charts", ["crypto", "cryptocurrency", "bitcoin", "ethereum", "finance", "prices", "charts", "markets"], "CoinGecko public API")  # v0.4 money + markets
b("crypto_news", "Crypto news", ["crypto", "cryptocurrency", "news", "bitcoin", "blockchain"], "Publisher RSS feeds")  # v0.4 money + markets

W = "https://{lang}.%s.org/w/rest.php/v1/search/page?q={q}&limit=5"
for proj, nm, tp in [("wikivoyage","Wikivoyage",["travel","places","tourism"]),("wikiquote","Wikiquote",["quotes","people","literature"]),
                     ("wikisource","Wikisource",["texts","history","literature","law"]),("wikibooks","Wikibooks",["textbooks","how-to","learning"]),
                     ("wikinews","Wikinews",["news","events"])]:
    e(proj, nm, tp, W % proj, "pages", "title", "excerpt", "https://{lang}.%s.org/wiki/{key}" % proj, license="CC BY-SA 4.0")

e("europepmc", "Europe PMC (incl. PubMed)", ["medicine","health","biomedical","papers","pubmed"], "https://www.ebi.ac.uk/europepmc/webservices/rest/search?query={q}&format=json&pageSize=5", "resultList.result", "title", "authorString", "https://europepmc.org/article/{source}/{id}", "firstPublicationDate", license="metadata open; article licenses vary")
e("pubmed", "PubMed (NCBI E-utilities)", ["medicine","health","biomedical","pubmed"], "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/esearch.fcgi?db=pubmed&term={q}&retmode=json&retmax=5", "esearchresult.idlist", ".", "", "https://pubmed.ncbi.nlm.nih.gov/{.}/", rate=180, license="NLM terms; abstracts may be copyrighted")
e("openfda_label", "openFDA drug labels", ["medicine","drugs","side effects","dosage","fda"], "https://api.fda.gov/drug/label.json?search={q}&limit=3", "results", "openfda.brand_name.0|spl_product_data_elements.0|purpose.0", "indications_and_usage.0|purpose.0", "", "effective_time", rate=40, license="CC0 (openFDA)")
e("openfda_food_recall", "openFDA food recalls", ["food","recalls","safety","fda"], "https://api.fda.gov/food/enforcement.json?search={q}&limit=3", "results", "product_description", "reason_for_recall", "", "recall_initiation_date", rate=40, license="CC0 (openFDA)")
e("openfda_device_recall", "openFDA medical device recalls", ["medicine","devices","recalls","fda"], "https://api.fda.gov/device/recall.json?search={q}&limit=3", "results", "product_description", "reason_for_recall", "", "event_date_initiated", rate=40, license="CC0 (openFDA)")
e("clinicaltrials", "ClinicalTrials.gov", ["medicine","clinical trials","health","research"], "https://clinicaltrials.gov/api/v2/studies?query.term={q}&pageSize=5", "studies", "protocolSection.identificationModule.briefTitle", "protocolSection.descriptionModule.briefSummary", "https://clinicaltrials.gov/study/{protocolSection.identificationModule.nctId}", "protocolSection.statusModule.startDateStruct.date", license="US public domain")
e("who_gho", "WHO Global Health Observatory indicators", ["health","statistics","global","who"], "https://ghoapi.azureedge.net/api/Indicator?$filter=contains(IndicatorName,%27{q}%27)", "value", "IndicatorName", "IndicatorCode", "", "", license="CC BY-NC-SA 3.0 IGO")
e("pubchem", "PubChem compounds", ["chemistry","compounds","molecules","science"], "https://pubchem.ncbi.nlm.nih.gov/rest/pug/compound/name/{q}/property/MolecularFormula,MolecularWeight,IUPACName/JSON", "PropertyTable.Properties", "IUPACName", "MolecularFormula", "https://pubchem.ncbi.nlm.nih.gov/compound/{CID}", rate=300, license="US public domain (NCBI)")
e("uniprot", "UniProt proteins", ["biology","proteins","genes","science"], "https://rest.uniprot.org/uniprotkb/search?query={q}&size=5&format=json", "results", "proteinDescription.recommendedName.fullName.value", "organism.scientificName", "https://www.uniprot.org/uniprotkb/{primaryAccession}", license="CC BY 4.0")
e("gbif", "GBIF species", ["biology","species","animals","plants","nature"], "https://api.gbif.org/v1/species/search?q={q}&limit=5", "results", "scientificName", "kingdom", "https://www.gbif.org/species/{key}", license="CC BY 4.0 / CC0")
e("inaturalist", "iNaturalist taxa", ["biology","species","animals","plants","nature"], "https://api.inaturalist.org/v1/taxa?q={q}&per_page=5", "results", "name", "preferred_common_name", "wikipedia_url", rate=60, license="CC BY-NC (varies)")
e("doaj", "DOAJ open-access articles", ["academic","open access","papers","journals"], "https://doaj.org/api/search/articles/{q}?pageSize=5", "results", "bibjson.title", "bibjson.abstract", "bibjson.link.0.url", "created_date", license="CC0 (metadata)")
e("semantic_scholar", "Semantic Scholar", ["academic","papers","citations","research"], "https://api.semanticscholar.org/graph/v1/paper/search?query={q}&limit=5&fields=title,abstract,url,year", "data", "title", "abstract", "url", "year", rate=20, license="Semantic Scholar API terms")
e("datacite", "DataCite DOIs (datasets)", ["academic","datasets","doi","research"], "https://api.datacite.org/dois?query={q}&page[size]=5", "data", "attributes.titles.0.title", "attributes.descriptions.0.description", "https://doi.org/{id}", "attributes.publicationYear", license="CC0 (metadata)")
e("zenodo", "Zenodo records", ["academic","datasets","software","research"], "https://zenodo.org/api/records?q={q}&size=5", "hits.hits", "metadata.title", "metadata.description", "links.html", "metadata.publication_date", license="metadata CC0")
e("zippopotam", "Zippopotam.us postcodes (US)", ["geography","postal codes","zip"], "https://api.zippopotam.us/us/{q}", "places", "place name", "state", "", "", license="see provider terms")
e("openfoodfacts", "Open Food Facts", ["food","nutrition","ingredients","products"], "https://world.openfoodfacts.org/cgi/search.pl?search_terms={q}&search_simple=1&json=1&page_size=5", "products", "product_name", "ingredients_text", "url", "", rate=10, license="ODbL")
e("themealdb", "TheMealDB recipes", ["food","recipes","cooking"], "https://www.themealdb.com/api/json/v1/1/search.php?s={q}", "meals", "strMeal", "strInstructions", "strSource", "", license="free tier (public test key 1)")
e("thecocktaildb", "TheCocktailDB", ["drinks","cocktails","recipes"], "https://www.thecocktaildb.com/api/json/v1/1/search.php?s={q}", "drinks", "strDrink", "strInstructions", "", "", license="free tier (public test key 1)")
e("openbrewerydb", "Open Brewery DB", ["food","drink","beer","places"], "https://api.openbrewerydb.org/v1/breweries/search?query={q}&per_page=5", "", "name", "city", "website_url", "", license="see provider terms")
e("gutendex", "Gutendex (Project Gutenberg)", ["books","literature","classics","public domain"], "https://gutendex.com/books?search={q}", "results", "title", "authors.0.name", "https://www.gutenberg.org/ebooks/{id}", "", license="public-domain texts")
e("googlebooks", "Google Books", ["books","literature","isbn","authors"], "https://www.googleapis.com/books/v1/volumes?q={q}&maxResults=5", "items", "volumeInfo.title", "volumeInfo.description", "volumeInfo.infoLink", "volumeInfo.publishedDate", license="Google APIs terms")
e("poetrydb", "PoetryDB", ["poetry","literature"], "https://poetrydb.org/title/{q}", "", "title", "author", "", "", license="see provider terms")
e("bible", "bible-api.com", ["religion","bible","texts"], "https://bible-api.com/{q}", "", "reference", "text", "", "", license="public-domain translations (WEB)")
e("loc", "Library of Congress", ["history","archives","government","culture"], "https://www.loc.gov/search/?q={q}&fo=json&c=5", "results", "title", "description.0", "url", "date", rate=20, license="mostly US public domain; rights vary")
e("internet_archive", "Internet Archive", ["history","archives","books","media"], "https://archive.org/advancedsearch.php?q={q}&fl[]=identifier&fl[]=title&fl[]=description&fl[]=date&rows=5&output=json", "response.docs", "title", "description", "https://archive.org/details/{identifier}", "date", license="item licenses vary")
e("wayback", "Wayback Machine availability", ["history","web","archives"], "https://archive.org/wayback/available?url={q}", "archived_snapshots", "closest.url", "closest.timestamp", "closest.url", "closest.timestamp", license="Internet Archive terms")
e("onthisday", "Wikipedia: On this day", ["history","events","today"], "https://api.wikimedia.org/feed/v1/wikipedia/en/onthisday/selected/{MM}/{DD}", "selected", "text", "pages.0.extract", "pages.0.content_urls.desktop.page", "year", license="CC BY-SA 4.0", q=False)
e("nobel", "Nobel Prize laureates", ["history","science","people","prizes"], "https://api.nobelprize.org/2.1/laureates?name={q}", "laureates", "knownName.en", "nobelPrizes.0.motivation.en", "wikipedia.english", "nobelPrizes.0.awardYear", license="CC0")
e("musicbrainz", "MusicBrainz artists", ["music","artists","bands"], "https://musicbrainz.org/ws/2/artist?query={q}&fmt=json&limit=5", "artists", "name", "disambiguation", "https://musicbrainz.org/artist/{id}", "life-span.begin", rate=50, license="CC0 (core data)")
e("musicbrainz_release", "MusicBrainz release groups", ["music","albums","releases"], "https://musicbrainz.org/ws/2/release-group?query={q}&fmt=json&limit=5", "release-groups", "title", "artist-credit.0.name", "https://musicbrainz.org/release-group/{id}", "first-release-date", rate=50, license="CC0 (core data)")
e("itunes", "iTunes Search (music)", ["music","songs","albums","podcasts"], "https://itunes.apple.com/search?term={q}&limit=5", "results", "trackName", "artistName", "trackViewUrl", "releaseDate", rate=20, license="Apple terms")
e("itunes_movies", "iTunes Search (movies)", ["movies","film","cinema"], "https://itunes.apple.com/search?term={q}&media=movie&limit=5", "results", "trackName", "longDescription", "trackViewUrl", "releaseDate", rate=20, license="Apple terms")
e("itunes_podcasts", "iTunes Search (podcasts)", ["podcasts","audio"], "https://itunes.apple.com/search?term={q}&media=podcast&limit=5", "results", "collectionName", "artistName", "collectionViewUrl", "releaseDate", rate=20, license="Apple terms")
e("tvmaze", "TVmaze", ["tv","shows","series","entertainment"], "https://api.tvmaze.com/search/shows?q={q}", "", "show.name", "show.summary", "show.url", "show.premiered", rate=20, license="CC BY-SA 4.0")
e("met", "The Met Collection", ["art","museums","culture"], "https://collectionapi.metmuseum.org/public/collection/v1/search?q={q}", "objectIDs", ".", "", "https://www.metmuseum.org/art/collection/search/{.}", "", rate=80, license="CC0 (open access)")
e("artic", "Art Institute of Chicago", ["art","museums","paintings"], "https://api.artic.edu/api/v1/artworks/search?q={q}&limit=5&fields=id,title,artist_display,date_display", "data", "title", "artist_display", "https://www.artic.edu/artworks/{id}", "date_display", rate=60, license="CC0 (data)")
e("cleveland_art", "Cleveland Museum of Art", ["art","museums"], "https://openaccess-api.clevelandart.org/api/artworks/?q={q}&limit=5", "data", "title", "creators.0.description", "url", "creation_date", license="CC0")
e("vam", "Victoria and Albert Museum", ["art","design","museums"], "https://api.vam.ac.uk/v2/objects/search?q={q}&page_size=5", "records", "_primaryTitle", "_primaryMaker.name", "https://collections.vam.ac.uk/item/{systemNumber}", "_primaryDate", license="V&A terms")
e("openverse", "Openverse (CC images)", ["images","art","photos","creative commons"], "https://api.openverse.org/v1/images/?q={q}&page_size=5", "results", "title", "creator", "foreign_landing_url", "", rate=20, license="per-item CC licenses")
e("nasa_images", "NASA Image and Video Library", ["space","nasa","astronomy","images"], "https://images-api.nasa.gov/search?q={q}&media_type=image", "collection.items", "data.0.title", "data.0.description", "links.0.href", "data.0.date_created", license="NASA media guidelines (mostly public domain)")
e("spaceflight_news", "Spaceflight News", ["space","news","launches"], "https://api.spaceflightnewsapi.net/v4/articles/?search={q}&limit=5", "results", "title", "summary", "url", "published_at", license="see provider terms")
e("launch_library", "Launch Library 2", ["space","launches","rockets"], "https://ll.thespacedevs.com/2.2.0/launch/?search={q}&limit=5", "results", "name", "mission.description", "url", "net", rate=1, license="see provider terms (15 req/h keyless)")
e("usgs_quakes", "USGS earthquakes (latest)", ["earthquakes","geology","disasters"], "https://earthquake.usgs.gov/fdsnws/event/1/query?format=geojson&limit=8&orderby=time&minmagnitude=4", "features", "properties.title", "properties.place", "properties.url", "properties.time", license="US public domain", q=False)
e("dictionaryapi", "Free Dictionary API", ["dictionary","language","words","definitions"], "https://api.dictionaryapi.dev/api/v2/entries/en/{q}", "", "word", "meanings.0.definitions.0.definition", "sourceUrls.0", "", license="CC BY-SA (Wiktionary-derived)")
e("datamuse", "Datamuse (related words)", ["language","synonyms","words","rhymes"], "https://api.datamuse.com/words?ml={q}&max=10", "", "word", "score", "", "", rate=100, license="see provider terms")
e("github_repos", "GitHub repositories", ["code","software","open source"], "https://api.github.com/search/repositories?q={q}&per_page=5", "items", "full_name", "description", "html_url", "updated_at", rate=10, license="GitHub terms")
e("stackoverflow", "Stack Overflow", ["code","programming","how-to","tech"], "https://api.stackexchange.com/2.3/search/advanced?order=desc&sort=relevance&q={q}&site=stackoverflow&pagesize=5", "items", "title", "tags.0", "link", "creation_date", rate=30, license="CC BY-SA")
e("hackernews", "Hacker News (Algolia)", ["tech","news","startups"], "https://hn.algolia.com/api/v1/search?query={q}&hitsPerPage=5", "hits", "title", "story_text", "url", "created_at", license="see provider terms")
e("npm", "npm registry", ["code","javascript","packages"], "https://registry.npmjs.org/-/v1/search?text={q}&size=5", "objects", "package.name", "package.description", "package.links.npm", "package.date", license="npm terms")
e("crates", "crates.io", ["code","rust","packages"], "https://crates.io/api/v1/crates?q={q}&per_page=5", "crates", "name", "description", "https://crates.io/crates/{id}", "updated_at", rate=60, license="crates.io terms")
e("endoflife", "endoflife.date", ["software","versions","support","eol"], "https://endoflife.date/api/{q}.json", "", "cycle", "eol", "", "releaseDate", license="MIT")
e("federal_register", "US Federal Register", ["law","government","regulations","us"], "https://www.federalregister.gov/api/v1/documents.json?conditions[term]={q}&per_page=5", "results", "title", "abstract", "html_url", "publication_date", license="US public domain")
e("courtlistener", "CourtListener opinions", ["law","courts","cases","us"], "https://www.courtlistener.com/api/rest/v4/search/?q={q}&type=o", "results", "caseName", "court", "https://www.courtlistener.com{absolute_url}", "dateFiled", rate=5, license="Free Law Project terms")
e("datagov", "Data.gov (US datasets)", ["government","datasets","statistics","us"], "https://catalog.data.gov/api/3/action/package_search?q={q}&rows=5", "result.results", "title", "notes", "https://catalog.data.gov/dataset/{name}", "metadata_modified", license="US public domain / dataset licenses")
e("datagovuk", "data.gov.uk", ["government","datasets","uk"], "https://ckan.publishing.service.gov.uk/api/action/package_search?q={q}&rows=5", "result.results", "title", "notes", "https://www.data.gov.uk/dataset/{id}", "metadata_modified", license="OGL v3 / dataset licenses")
e("opencanada", "Open Government Canada", ["government","datasets","canada"], "https://open.canada.ca/data/api/action/package_search?q={q}&rows=5", "result.results", "title", "notes", "https://open.canada.ca/data/en/dataset/{id}", "metadata_modified", license="OGL-Canada")
e("datagovau", "data.gov.au", ["government","datasets","australia"], "https://data.gov.au/data/api/3/action/package_search?q={q}&rows=5", "result.results", "title", "notes", "https://data.gov.au/dataset/{name}", "metadata_modified", license="CC BY / dataset licenses")
e("worldbank_gdp", "World Bank GDP (by ISO country code)", ["economics","gdp","countries","finance"], "https://api.worldbank.org/v2/country/{q}/indicator/NY.GDP.MKTP.CD?format=json&per_page=5", "1", "country.value", "value", "", "date", license="CC BY 4.0")
e("worldbank_pop", "World Bank population (by ISO country code)", ["demographics","population","countries"], "https://api.worldbank.org/v2/country/{q}/indicator/SP.POP.TOTL?format=json&per_page=5", "1", "country.value", "value", "", "date", license="CC BY 4.0")
e("dbnomics", "DBnomics (IMF, OECD, Eurostat, ECB… series)", ["economics","statistics","inflation","finance"], "https://api.db.nomics.world/v22/search?q={q}&limit=5", "results.docs", "name", "provider_name", "https://db.nomics.world/{provider_code}/{code}", "indexed_at", license="per-provider")
e("frankfurter", "Frankfurter exchange rates (ECB)", ["finance","currency","exchange rates"], "https://api.frankfurter.app/latest?from={q}", "", "base", "rates", "", "date", license="ECB data, free")
e("coingecko", "CoinGecko search", ["crypto","finance","coins"], "https://api.coingecko.com/api/v3/search?query={q}", "coins", "name", "symbol", "https://www.coingecko.com/en/coins/{id}", "", rate=10, license="CoinGecko terms (attribution)")
e("treasury_debt", "US Treasury: debt to the penny", ["finance","government","us","debt"], "https://api.fiscaldata.treasury.gov/services/api/fiscal_service/v2/accounting/od/debt_to_penny?sort=-record_date&page[size]=1", "data", "record_date", "tot_pub_debt_out_amt", "", "record_date", license="US public domain", q=False)
e("thesportsdb_teams", "TheSportsDB teams", ["sports","teams","football","basketball"], "https://www.thesportsdb.com/api/v1/json/3/searchteams.php?t={q}", "teams", "strTeam", "strDescriptionEN", "strWebsite", "intFormedYear", license="free tier (public test key 3)")
e("thesportsdb_players", "TheSportsDB players", ["sports","players","athletes"], "https://www.thesportsdb.com/api/v1/json/3/searchplayers.php?p={q}", "player", "strPlayer", "strDescriptionEN", "", "dateBorn", license="free tier (public test key 3)")
e("f1", "Formula 1 (Jolpica/Ergast) current standings", ["sports","formula 1","racing"], "https://api.jolpi.ca/ergast/f1/current/driverStandings.json", "MRData.StandingsTable.StandingsLists.0.DriverStandings", "Driver.familyName", "points", "Driver.url", "", license="see provider terms", q=False)
e("nhtsa_models", "NHTSA vPIC models by make", ["vehicles","cars","models"], "https://vpic.nhtsa.dot.gov/api/vehicles/getmodelsformake/{q}?format=json", "Results", "Model_Name", "Make_Name", "", "", license="US public domain")
e("holidays", "Nager.Date public holidays (next, worldwide)", ["holidays","calendar","dates"], "https://date.nager.at/api/v3/NextPublicHolidaysWorldwide", "", "localName", "countryCode", "", "date", license="MIT", q=False)
