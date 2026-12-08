package ro.ubm.sd.node;

import java.net.InetAddress;
import java.util.List;

import ro.ubm.sd.common.Discovery.Member;
import ro.ubm.sd.common.Discovery.State;

public class StorageNodeCheck {
    public static void main(String[] args) throws Exception {
        List<Member> members = List.of(
                member("n10", 7010, State.CAZUT),
                member("n2", 7002, State.SUSPECT),
                member("a b", 7099, State.ACTIV), // ID strain de pe retea: nu are voie sa strice antetul
                member("n1", 7001, State.ACTIV));

        check(StorageNode.nodesReply("n1", "n3", 7, "10.0.0.1", 7001, members).equals("NOT_COORDINATOR n3"),
                "nod obisnuit: trimite clientul la coordonator");
        check(StorageNode.nodesReply("n1", null, 7, "10.0.0.1", 7001, members).equals("NOT_COORDINATOR"),
                "alegere in curs: coordonator necunoscut");
        check(StorageNode.nodesReply("n3", "n3", 7, "10.0.0.3", 7003, members).equals(
                        "NODES n3 7 n1;127.0.0.1;7001;ACTIV n2;127.0.0.1;7002;SUSPECT n3;10.0.0.3;7003;ACTIV n10;127.0.0.1;7010;CAZUT"),
                "coordonator: mandatul, apoi lista sortata dupa rang, cu el insusi si cu starile");
    }

    private static Member member(String id, int port, State state) {
        return new Member(id, InetAddress.getLoopbackAddress(), port, System.currentTimeMillis(), state);
    }

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError(name);
        }
        System.out.println("OK: " + name);
    }
}
