package ro.ubm.sd.node;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ro.ubm.sd.common.Discovery.Member;
import ro.ubm.sd.common.Discovery.State;
import ro.ubm.sd.common.Protocol;

// Alegerea coordonatorului cu Bully: castiga nodul viu cu rangul cel mai mare
final class Bully {
    static final int TIMEOUT_MS = 500;
    static final long WAIT_MS = 2000;
    // o runda de HELLO (2 s) inainte de prima alegere, altfel nodul nu-si cunoaste grupul si se declara singur lider
    static final long START_DELAY_MS = 2500;
    private static final Pattern ID = Pattern.compile("n(\\d{1,9})");

    private final String selfId;
    private final int selfRank;
    private final Map<String, Member> members;
    private final Consumer<String> log;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "bully");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean electing = new AtomicBoolean(false);
    private final Object lock = new Object(); // pentru asteptarea COORDINATOR
    private volatile String coordinator;
    private long epoch; // cel mai mare mandat vazut; creste la fiecare victorie (protejat de this)

    Bully(String selfId, Map<String, Member> members, Consumer<String> log) {
        this.selfId = selfId;
        this.selfRank = rank(selfId);
        this.members = members;
        this.log = log;
    }

    // n10 > n2: rangul e numarul din ID; -1 pentru orice alt format (ID-urile vin si de pe retea)
    static int rank(String id) {
        if (id == null) {
            return -1;
        }
        Matcher m = ID.matcher(id);
        return m.matches() ? Integer.parseInt(m.group(1)) : -1;
    }

    // Mandatul vine de pe retea: numar >= 0, altfel -1
    static long epochOf(String s) {
        try {
            long e = Long.parseLong(s);
            return e >= 0 ? e : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    String coordinator() {
        return coordinator;
    }

    synchronized long epoch() {
        return epoch;
    }

    void start() {
        CompletableFuture.delayedExecutor(START_DELAY_MS, TimeUnit.MILLISECONDS, pool)
                .execute(() -> startElection("pornire"));
    }

    // Raspunsul OK pleaca imediat; alegerea proprie ruleaza pe alt fir, altfel cel care a intrebat ar astepta peste timeout
    String onElection(String from, long senderEpoch) {
        log.accept("<- ELECTION de la " + from);
        observe(senderEpoch);
        pool.submit(() -> startElection("ELECTION de la " + from));
        return "OK " + selfId;
    }

    // Intoarce raspunsul: ACK, sau "STALE <mandat curent>" pentru un lider depasit
    String onCoordinator(String from, long senderEpoch) {
        synchronized (this) {
            if (senderEpoch < epoch) {
                log.accept("ignor COORDINATOR de la " + from + ": mandatul " + senderEpoch + " a expirat (curent " + epoch + ")");
                return "STALE " + epoch;
            }
            epoch = senderEpoch;
            coordinator = from;
        }
        stopElection();
        log.accept("coordonator nou: " + from + " (mandat " + senderEpoch + ")");
        if (rank(from) < selfRank) {
            startElection("coordonator mai mic: " + from); // il "bruscam"
        }
        return "ACK";
    }

    // Un mandat mai mare decat al meu inseamna ca intre timp a fost ales altcineva
    private synchronized void observe(long seen) {
        if (seen > epoch) {
            if (selfId.equals(coordinator)) {
                log.accept("mandatul meu (" + epoch + ") a expirat, curent " + seen);
                coordinator = null;
            }
            epoch = seen;
        }
    }

    void onMemberChange(Member m) {
        if (m.id().equals(coordinator) && m.state() == State.CAZUT) {
            coordinator = null;
            startElection("coordonatorul " + m.id() + " a cazut");
        } else if (selfId.equals(coordinator) && m.state() == State.ACTIV && rank(m.id()) > selfRank) {
            // nod nou mai mare sau fost lider inghetat care revine: fara asta ar ramane doi coordonatori
            startElection("nod mai mare activ: " + m.id());
        }
    }

    private void startElection(String reason) {
        if (!electing.compareAndSet(false, true)) {
            return; // deja alegem
        }
        log.accept("ALEGERE pornita (" + reason + ")");
        pool.submit(this::runElection);
    }

    private void runElection() {
        try {
            while (true) {
                boolean anyOk = false;
                for (Member m : alive(r -> r > selfRank)) {
                    String reply = send(m, "ELECTION " + selfId + " " + epoch());
                    if (reply != null && reply.startsWith("OK")) {
                        anyOk = true;
                    }
                }
                if (!electing.get()) {
                    return; // a sosit COORDINATOR intre timp
                }
                if (!anyOk) {
                    becomeCoordinator();
                    return;
                }
                // Cineva mai mare a raspuns OK: el preia alegerea. Asteptam COORDINATOR.
                long deadline = System.currentTimeMillis() + WAIT_MS;
                synchronized (lock) {
                    long left;
                    while (electing.get() && (left = deadline - System.currentTimeMillis()) > 0) {
                        lock.wait(left);
                    }
                }
                if (!electing.get()) {
                    return;
                }
                log.accept("niciun COORDINATOR in " + WAIT_MS + " ms, reiau alegerea");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void becomeCoordinator() {
        long term;
        synchronized (this) {
            term = ++epoch;
            coordinator = selfId;
        }
        stopElection();
        log.accept("*** SUNT COORDONATOR (" + selfId + ", mandat " + term + ") ***");
        // si catre cei mai mari: daca unul e viu dar n-a raspuns la timp, primeste COORDINATOR de la un mai mic si ne contesta
        for (Member m : alive(r -> r >= 0)) {
            String reply = send(m, "COORDINATOR " + selfId + " " + term);
            if (reply != null && reply.startsWith("STALE ")) {
                observe(epochOf(reply.substring(6))); // m-am trezit dupa ce a fost ales altul
                startElection("mandat expirat");
                return;
            }
        }
    }

    private void stopElection() {
        synchronized (lock) {
            electing.set(false);
            lock.notifyAll(); // trezeste bucla din runElection
        }
    }

    private List<Member> alive(IntPredicate rankFilter) {
        return members.values().stream()
                .filter(m -> m.state() != State.CAZUT && rankFilter.test(rank(m.id())))
                .toList();
    }

    // Trimite antetul ("TIP idPropriu mandat") si intoarce raspunsul, sau null daca nodul nu raspunde in TIMEOUT_MS
    private String send(Member to, String header) {
        String type = header.split(" ")[0];
        log.accept("-> " + type + " " + to.id());
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(to.address(), to.port()), TIMEOUT_MS);
            s.setSoTimeout(TIMEOUT_MS);
            Protocol.writeHeader(new DataOutputStream(new BufferedOutputStream(s.getOutputStream())), header);
            return String.join(" ", Protocol.readHeader(new DataInputStream(new BufferedInputStream(s.getInputStream()))));
        } catch (IOException | IllegalArgumentException e) { // port invalid venit intr-un HELLO: tratat ca nod care nu raspunde
            log.accept("   " + to.id() + " nu raspunde (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }
}
