package org.watermedia.integration.peer;

import java.util.*;

/** Select one private, locally assigned IPv4 address. Never guess between LANs. */
public final class PeerNetworkPolicy {
    private PeerNetworkPolicy() {}
    public record Candidate(String address, String name, boolean up, boolean loopback, boolean virtual, boolean pointToPoint) {}
    public record Selection(String address, String reason) {}
    static boolean privateIP(String ip) {
        if(ip==null||!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))return false;
        String[] parts=ip.split("\\.");int[] n=new int[4];
        for(int i=0;i<4;i++){n[i]=Integer.parseInt(parts[i]);if(n[i]>255||!parts[i].equals(Integer.toString(n[i])))return false;}
        return n[0]==10 || n[0]==192&&n[1]==168 || n[0]==172&&n[1]>=16&&n[1]<=31 || n[0]==100&&n[1]>=64&&n[1]<=127;
    }
    private static boolean tailIP(String ip){return privateIP(ip)&&ip.startsWith("100.");}
    private static boolean usable(Candidate c){return c.up&&!c.loopback&&privateIP(c.address);}
    private static boolean excluded(String name){
        String s=name.toLowerCase(Locale.ROOT);
        return s.matches(".*(virtualbox|vmware|vethernet|hyper-v|hyperv|host-only|host only|docker|podman|wsl|wireguard|openvpn|zerotier|hamachi|radmin|nordlynx|vpn|tunnel|loopback|bluetooth|npcap|wi-fi direct|wifi direct).*" )
            || s.matches("(^|.*\\s)(tun|tap|veth|virbr|br-|wg)[0-9a-z_-]*(\\s.*|$)");
    }
    public static Selection select(boolean enabled,String bind,List<Candidate> candidates){
        if(!enabled)return new Selection(null,"disabled by user");
        if(!bind.equalsIgnoreCase("auto")&&!bind.equalsIgnoreCase("tailscale")){
            for(Candidate c:candidates)if(usable(c)&&c.address.equals(bind))return new Selection(bind,"explicit private address");
            return new Selection(null,"configured address is not assigned to an active private interface");
        }
        var tail=new TreeSet<String>();var lan=new TreeSet<String>();
        for(Candidate c:candidates){
            if(!usable(c))continue;
            if(c.name.toLowerCase(Locale.ROOT).contains("tailscale")){if(tailIP(c.address))tail.add(c.address);continue;}
            if(!tailIP(c.address)&&!c.virtual&&!c.pointToPoint&&!excluded(c.name))lan.add(c.address);
        }
        if(tail.size()==1)return new Selection(tail.first(),"automatic Tailscale");
        if(tail.size()>1)return new Selection(null,"multiple Tailscale addresses; set bind explicitly");
        if(bind.equalsIgnoreCase("tailscale"))return new Selection(null,"no active Tailscale IPv4");
        if(lan.size()==1)return new Selection(lan.first(),"automatic LAN");
        return new Selection(null,lan.isEmpty()?"no eligible private LAN or Tailscale IPv4":"multiple LAN addresses; set bind explicitly");
    }
}
