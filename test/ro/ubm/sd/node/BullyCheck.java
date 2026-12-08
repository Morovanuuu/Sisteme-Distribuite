package ro.ubm.sd.node;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import ro.ubm.sd.common.Discovery.Member;
import ro.ubm.sd.common.Discovery.State;

public class BullyCheck {
    public static void main(String[] args) throws Exception {
        check(Bully.rank("n1") == 1, "n1 are rang 1");
        check(Bully.rank("n10") > Bully.rank("n2"), "n10 e mai mare decat n2 (numeric, nu text)");
        check(Bully.rank("abc") == -1, "ID fara format n<numar>: -1");
        check(Bully.rank("n") == -1, "doar 'n': -1");
        check(Bully.rank("n-3") == -1, "numar negativ: -1");
        check(Bully.rank(null) == -1, "null: -1");
        check(Bully.epochOf("7") == 7 && Bully.epochOf("-1") == -1 && Bully.epochOf("x") == -1, "mandat: numar >= 0, altfel -1");
        electionSurvivesBadPort();
        coordinatorAnnouncedToHigherNodes();
        staleCoordinatorRejected();
        electionCarriesEpoch();
        expiredLeaderWinsWithHigherEpoch();
    }

    private static void staleCoordinatorRejected() {
        Bully b = new Bully("n1", new ConcurrentHashMap<>(), s -> { });
        check(b.onCoordinator("n3", 5).equals("ACK"), "COORDINATOR cu mandat nou: acceptat");
        check(b.onCoordinator("n2", 3).equals("STALE 5") && "n3".equals(b.coordinator()),
                "COORDINATOR cu mandat vechi: refuzat, coordonatorul ramane n3");
    }

    // ELECTION aduce mandatul curent: castigatorul urmator ia un numar mai mare decat toate cele vazute
    private static void electionCarriesEpoch() throws InterruptedException {
        Bully b = new Bully("n1", new ConcurrentHashMap<>(), s -> { });
        b.onElection("n0", 7);
        Thread.sleep(500);
        check("n1".equals(b.coordinator()) && b.epoch() == 8, "dupa ELECTION cu mandat 7, castigatorul ia mandatul 8");
    }

    // Lider vechi (mandat 1) care afla de la un nod ca mandatul curent e 9: renunta si castiga din nou cu 10
    private static void expiredLeaderWinsWithHigherEpoch() throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        List<String> received = new CopyOnWriteArrayList<>();
        try (ServerSocket fake = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                while (true) {
                    try (Socket s = fake.accept()) {
                        String msg = new DataInputStream(s.getInputStream()).readUTF();
                        received.add(msg);
                        new DataOutputStream(s.getOutputStream()).writeUTF(Long.parseLong(msg.split(" ")[2]) < 9 ? "STALE 9" : "ACK");
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            Map<String, Member> members = new ConcurrentHashMap<>();
            members.put("n1", member("n1", fake.getLocalPort()));
            new Bully("n3", members, logs::add).onCoordinator("n0", 0);
            Thread.sleep(1000);
            check(logs.contains("mandatul meu (1) a expirat, curent 9"), "liderul vechi afla ca mandatul lui a expirat");
            check(received.contains("COORDINATOR n3 10"), "si castiga din nou cu mandatul 10");
        }
    }

    // Un HELLO cu port invalid (ex. 99999) nu are voie sa blocheze alegerea pentru totdeauna
    private static void electionSurvivesBadPort() throws InterruptedException {
        List<String> logs = new CopyOnWriteArrayList<>();
        Map<String, Member> members = new ConcurrentHashMap<>();
        members.put("n9", member("n9", 99999));
        new Bully("n1", members, logs::add).onCoordinator("n0", 0); // coordonator mai mic: porneste alegerea
        Thread.sleep(1000);
        check(logs.contains("*** SUNT COORDONATOR (n1, mandat 1) ***"), "port invalid in HELLO: alegerea se termina");
    }

    // Un nod mai mare care nu raspunde la ELECTION trebuie totusi sa afle de noul coordonator, ca sa-l poata contesta
    private static void coordinatorAnnouncedToHigherNodes() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        try (ServerSocket fake = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                while (true) {
                    try (Socket s = fake.accept()) {
                        received.add(new DataInputStream(s.getInputStream()).readUTF()); // inchide fara raspuns
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            Map<String, Member> members = new ConcurrentHashMap<>();
            members.put("n2", member("n2", fake.getLocalPort()));
            new Bully("n1", members, s -> { }).onCoordinator("n0", 0);
            Thread.sleep(1000);
            check(received.contains("COORDINATOR n1 1"), "COORDINATOR ajunge si la nodurile mai mari");
        }
    }

    private static Member member(String id, int port) {
        return new Member(id, InetAddress.getLoopbackAddress(), port, System.currentTimeMillis(), State.ACTIV);
    }

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError(name);
        }
        System.out.println("OK: " + name);
    }
}
