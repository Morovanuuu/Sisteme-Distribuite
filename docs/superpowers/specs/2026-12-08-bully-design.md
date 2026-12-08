# Etapa 5 – Alegerea coordonatorului cu Bully

## De ce
Coordonatorul e fixat acum cu `--coordinator`, deci e punct unic de cadere. Cerinta din `docs/cerinte.md`:
noul coordonator e ales in max 10 s dupa o cadere (demo pasul 6: `kill -9` pe coordonator).

## Scop / ce NU intra
- Intra: alegere Bully intre nodurile de stocare, vizibila in loguri; `--coordinator` dispare.
- Nu intra (acum): numar de mandat (epoch), afisarea coordonatorului in `nodes`, refacerea metadatelor (Etapa 6).

## Abordari
- **A (aleasa):** grupul = membrii din `Discovery`; alegerea porneste cand coordonatorul devine CAZUT;
  ELECTION/OK/COORDINATOR pe portul TCP existent, cu `Protocol.writeHeader/readHeader`.
- B: `BullyNode` din laborator copiat (port separat, PING propriu, lista fixa de ID-uri) – doua detectoare, lista scrisa de mana.
- C: mesaje de alegere pe multicast UDP – un OK pierdut duce la doi lideri.

## Design
- **Rang:** ID-ul `n<numar>` se compara dupa numar (`n10` > `n2`); ID in alt format → eroare la pornire.
- **Mesaje** (o conexiune scurta, timeout 500 ms):
  - `ELECTION <id>` → raspuns `OK <id>`; receptorul porneste propria alegere pe alt fir (capcana din TODO 2 al laboratorului).
  - `COORDINATOR <id>` → raspuns `ACK`; receptorul retine coordonatorul; daca vine de la un nod mai mic, porneste alegere.
- **Alegere:** ELECTION catre membrii cu rang mai mare care nu sunt CAZUT. Niciun OK → devine coordonator si trimite
  COORDINATOR celor mai mici. Cel putin un OK → asteapta COORDINATOR 2 s, apoi reia.
- **Declansatori:**
  1. pornire: dupa 2,5 s (o runda de HELLO, ca nodul sa-si cunoasca grupul);
  2. coordonatorul curent devine CAZUT;
  3. sunt coordonator si un nod cu rang mai mare devine ACTIV (nod nou sau lider inghetat care revine) – evita doi lideri.
- **Loguri:** `ALEGERE pornita (motiv)`, `-> ELECTION n3`, `*** SUNT COORDONATOR (n3) ***`, `coordonator nou: n3`.

## Lasat la implementare
Verificare: o mica clasa de test pentru compararea rangurilor + masurare manuala din loguri (kill pe coordonator,
timp pana la `coordonator nou`), sectiune noua in README.
