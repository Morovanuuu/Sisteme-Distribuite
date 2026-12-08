# Sistem de Fișiere Distribuit 

## Compilare
Proiectul folosește structura standard. Pentru a compila clasele în folderul `target/classes`:
```bash
# Calea manuală:
mkdir -p target/classes
javac --release 17 -d target/classes src/ro/ubm/sd/common/*.java src/ro/ubm/sd/node/*.java src/ro/ubm/sd/client/*.java
```

## Pornire Procese

**1. Pornirea Nodurilor de Stocare (Nod 1, Nod 2, Nod 3)**

Coordonatorul nu se mai fixeaza la pornire: nodurile il aleg singure (vezi Etapa 5). ID-ul trebuie sa fie de forma `n<numar>`.
```bash
java -cp target/classes ro.ubm.sd.node.StorageNode --id n1 --port 7001 --dir data/n1
java -cp target/classes ro.ubm.sd.node.StorageNode --id n2 --port 7002 --dir data/n2
java -cp target/classes ro.ubm.sd.node.StorageNode --id n3 --port 7003 --dir data/n3
```

**2. Pornirea Clientului**
```bash
java -cp target/classes ro.ubm.sd.client.Client
```

Comenzi în client: `nodes`, `put <nod> <fișier>`, `get <nod> <nume> <destinație>`, `exit`. Numele fișierelor nu pot conține spații.

`nodes` cere lista coordonatorului (`GET_NODES`): clientul intreaba orice nod descoperit, iar un nod care nu e
coordonator raspunde `NOT_COORDINATOR <id>` si clientul repeta cererea la coordonator:
```
> nodes
n1   192.168.56.1:7001  ACTIV
n2   192.168.56.1:7002  ACTIV  [coordonator, mandat 3]
n3   192.168.56.1:7003  CAZUT
```
Daca coordonatorul tocmai a cazut: `Eroare: coordonatorul n3 nu raspunde`; in timpul alegerii: `Eroare: coordonator necunoscut (alegere in curs), reincearca`.

Grupul multicast este `239.255.0.k`, port 4446, unde `k` e numărul echipei (constanta `GROUP` din `Protocol.java`).

## Detectarea defectelor (Etapa 3)
`HELLO`-ul trimis la 2 s este și semnul de viață. Fiecare nod verifică la 500 ms de când nu a mai auzit de ceilalți:
fără `HELLO` de peste 3 s → `SUSPECT`, de peste 4 s → `CAZUT`, un `HELLO` nou → `ACTIV`. Un nod oprit forțat
este marcat `CAZUT` în max ~4,5 s. Fiecare schimbare de stare apare în log cu oră exactă:
```
10:43:55.890 [n1] nod n3@192.168.1.10:7003: CAZUT (ultimul HELLO acum 4485 ms)
```
Test: oprește un nod cu `Ctrl+C` (sau `taskkill /F /PID <pid>` / `kill -9 <pid>`) și urmărește logurile celorlalte.

## Alegerea coordonatorului (Etapa 5)
Coordonatorul e ales cu algoritmul **Bully**: castiga nodul viu cu numarul cel mai mare (`n10` > `n2`).
Grupul e lista din `Discovery`, iar mesajele merg pe portul TCP al nodului:

| Mesaj | Cine il trimite | Cui | Raspuns |
| :--- | :--- | :--- | :--- |
| `ELECTION <id> <mandat>` | nodul care porneste alegerea | nodurile mai mari, care nu sunt `CAZUT` | `OK <id>` |
| `COORDINATOR <id> <mandat>` | castigatorul | toate celelalte noduri | `ACK`, sau `STALE <mandat curent>` |

Fara niciun `OK` in 500 ms nodul devine coordonator; cu un `OK` asteapta `COORDINATOR` 2 s, apoi reia alegerea.
Alegerea porneste: la pornire (dupa 2,5 s, o runda de `HELLO`), cand coordonatorul devine `CAZUT`, si cand coordonatorul
vede un nod mai mare devenind `ACTIV` (nod nou sau fost lider inghetat), ca sa nu ramana doi coordonatori.

Masurat cu 3 noduri, `kill -9` pe coordonatorul n3: n2 devine coordonator dupa 3,5 s (cerinta: 10 s).
```
10:41:03.454 kill n3
10:41:06.458 [n1] nod n3@192.168.56.1:7003: CAZUT (ultimul HELLO acum 4479 ms)
10:41:06.459 [n1] ALEGERE pornita (coordonatorul n3 a cazut)
10:41:06.966 [n2] *** SUNT COORDONATOR (n2) ***
10:41:06.972 [n1] coordonator nou: n2
```
La repornire, n3 isi ia rolul inapoi (`coordonator nou: n3` pe n1 si n2 in ~2 s).

### Numarul de mandat (epoch)
Fiecare nod tine cel mai mare mandat vazut; castigatorul ia `mandat + 1` si il trimite in `COORDINATOR`.
Un `COORDINATOR` cu mandat mai mic e refuzat cu `STALE <mandat curent>`, iar liderul depasit renunta si reia alegerea.
`ELECTION` poarta si el mandatul, asa ca un lider inghetat care revine afla imediat ca a fost inlocuit:
```
[n3] mandatul meu (1) a expirat, curent 3
[n1] ignor COORDINATOR de la n3: mandatul 1 a expirat (curent 3)
```
Test: suspenda coordonatorul peste 5 s (Resource Monitor → clic dreapta pe `java.exe` → *Suspend Process*), apoi reia-l.
Limita: in primele milisecunde dupa trezire, inainte sa primeasca vreun mesaj, liderul vechi inca se crede coordonator;
inchiderea completa a ferestrei cere vot cu majoritate (ca in ZooKeeper/MongoDB), nu doar Bully.

## Verificare
```bash
javac --release 17 -d target/classes src/ro/ubm/sd/common/*.java src/ro/ubm/sd/node/*.java test/ro/ubm/sd/common/*.java test/ro/ubm/sd/node/*.java
java -cp target/classes ro.ubm.sd.common.ProtocolCheck
java -cp target/classes ro.ubm.sd.common.DiscoveryCheck
java -cp target/classes ro.ubm.sd.node.BullyCheck
java -cp target/classes ro.ubm.sd.node.StorageNodeCheck
```
