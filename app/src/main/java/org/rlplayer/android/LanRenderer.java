package org.rlplayer.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Session-scoped UPnP endpoint. Only answer the selected sender, never publish
 * the device globally, proxy arbitrary URLs, or serve files from the phone. */
final class LanRenderer implements AutoCloseable {
    interface Player { ReceiverSoap.Snapshot handle(ReceiverSoap.Request r) throws Exception; }
    private static final String renderer="urn:schemas-upnp-org:device:MediaRenderer:1";
    private final InetAddress peer;
    private final ServerSocket server=new ServerSocket();
    private final String id=UUID.randomUUID().toString();
    private final String path="/"+UUID.randomUUID()+"/";
    final String location;
    private final Player player;
    private MulticastSocket ssdp;
    private volatile Socket current;
    private final Runnable failure;

    static InetAddress address(String literal)throws IOException{
        if(!literal.matches("[0-9.]{7,15}"))throw new IOException("请填写发送端的局域网 IPv4 地址");
        String[] parts=literal.split("\\.",-1);
        if(parts.length!=4)throw new IOException("地址格式错误");
        byte[] bytes=new byte[4];
        for(int i=0;i<4;i++){
            if(!parts[i].matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(parts[i])>255)
                throw new IOException("地址格式错误");
            bytes[i]=(byte)Integer.parseInt(parts[i]);
        }
        InetAddress ip=InetAddress.getByAddress(bytes);
        if(!ip.isSiteLocalAddress())throw new IOException("仅支持局域网地址");
        return ip;
    }
    static URI media(String url,InetAddress peer)throws IOException{
        try{
            URI u=new URI(url);
            if(url.length()>8192||!"http".equalsIgnoreCase(u.getScheme())
                    ||!peer.getHostAddress().equals(u.getHost())||u.getRawUserInfo()!=null
                    ||u.getRawFragment()!=null||u.getPort()==0||u.getPort()>65535)
                throw new IOException("音频必须由选定的发送端提供");
            return u;
        }catch(URISyntaxException invalid){throw new IOException("音频地址无效");}
    }

    LanRenderer(InetAddress local,InetAddress peer,Player player,Runnable failure)throws IOException{
        this.peer=peer;this.player=player;this.failure=failure;
        boolean loop=local.isLoopbackAddress()&&peer.isLoopbackAddress();
        try{
            if(!loop&&(!local.isSiteLocalAddress()||!peer.isSiteLocalAddress()||local.equals(peer)))
                throw new IOException("局域网地址不匹配");
            server.bind(new InetSocketAddress(local,0),4);
            location="http://"+local.getHostAddress()+":"+server.getLocalPort()+path+"device.xml";
            if(!loop){
                var iface=NetworkInterface.getByInetAddress(local);
                if(iface==null)throw new IOException("网络已断开");
                ssdp=new MulticastSocket(null);
                ssdp.setReuseAddress(true);ssdp.bind(new InetSocketAddress(1900));
                ssdp.setNetworkInterface(iface);
                ssdp.joinGroup(new InetSocketAddress("239.255.255.250",1900),iface);
                new Thread(this::discover,"receiver-discovery").start();
            }
            new Thread(this::listen,"receiver-control").start();
        }catch(IOException|RuntimeException e){close();throw e;}
    }
    void discover(){
        byte[] buffer=new byte[4096];
        while(!server.isClosed()){
            DatagramPacket p=new DatagramPacket(buffer,buffer.length);
            try{
                ssdp.receive(p);
                if(!p.getAddress().equals(peer))continue;
                String query=new String(buffer,0,p.getLength(),StandardCharsets.US_ASCII);
                if(!query.startsWith("M-SEARCH * HTTP/1.1\r\n"))continue;
                String st="",man="";
                for(String line:query.split("\r\n")){
                    if(line.regionMatches(true,0,"ST:",0,3))st=line.substring(3).trim();
                    if(line.regionMatches(true,0,"MAN:",0,4))man=line.substring(4).trim();
                }
                if(!man.equalsIgnoreCase("\"ssdp:discover\""))continue;
                if(st.equals("ssdp:all"))st=renderer;
                if(!renderer.equals(st)&&!st.equals("urn:schemas-upnp-org:service:AVTransport:1")
                        &&!st.equals("upnp:rootdevice"))continue;
                byte[] response=("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=60\r\nEXT:\r\nLOCATION: "+location
                        +"\r\nSERVER: Android/1 UPnP/1.0 RLPlayer/1\r\nST: "+st+"\r\nUSN: uuid:"+id+"::"+st+"\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                ssdp.send(new DatagramPacket(response,response.length,peer,p.getPort()));
            }catch(IOException e){if(!server.isClosed())failure.run();return;}
        }
    }
    private void listen(){
        while(!server.isClosed()){
            Socket next;
            try{next=server.accept();}catch(IOException e){if(!server.isClosed())failure.run();return;}
            try(Socket s=next){
                current=s;
                if(server.isClosed()||!s.getInetAddress().equals(peer))continue;
                s.setSoTimeout(3000);
                String result;
                try{result=request(new BufferedInputStream(s.getInputStream()));}
                catch(Exception e){result=null;}
                byte[] body=(result==null?"":result).getBytes(StandardCharsets.UTF_8);
                OutputStream out=s.getOutputStream();
                out.write(("HTTP/1.1 "+(result==null?"400 Bad Request":"200 OK")
                        +"\r\nContent-Type: text/xml; charset=utf-8\r\nConnection: close\r\nContent-Length: "
                        +body.length+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);out.flush();
            }catch(IOException ignored){}finally{current=null;}
        }
    }
    private String request(InputStream in)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        ByteArrayOutputStream head=new ByteArrayOutputStream();
        int tail=0;
        while(tail!=0x0d0a0d0a){
            int c=in.read();
            if(c<0||head.size()>8192||System.nanoTime()>end)throw new IOException();
            head.write(c);tail=(tail<<8)|c;
        }
        String[] lines=head.toString("US-ASCII").split("\r\n");
        String[] parts=lines[0].split(" ");
        if(parts.length!=3||!parts[2].matches("HTTP/1\\.[01]"))throw new IOException();
        var headers=new HashMap<String,String>();
        for(int i=1;i<lines.length;i++){
            int k=lines[i].indexOf(':');
            if(k<1||headers.put(lines[i].substring(0,k).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(k+1).trim())!=null)throw new IOException();
        }
        if(headers.containsKey("transfer-encoding")||headers.containsKey("origin"))throw new IOException();
        if(parts[0].equals("GET")&&parts[1].equals(path+"device.xml"))
            return ReceiverSoap.description(id,path);
        boolean cm=parts[1].equals(path+"cm");
        if(!parts[0].equals("POST")||!cm&&!parts[1].equals(path+"av"))throw new IOException();
        int size=Integer.parseInt(headers.getOrDefault("content-length","0"));
        if(size<=0||size>65536)throw new IOException();
        byte[] xml=new byte[size];
        for(int pos=0;pos<size;){
            int n=in.read(xml,pos,size-pos);
            if(n<=0||System.nanoTime()>end)throw new IOException();
            pos+=n;
        }
        var r=ReceiverSoap.parse(cm,headers.getOrDefault("soapaction",""),xml);
        if(r.action().equals("SetAVTransportURI"))media(r.uri(),peer);
        if(server.isClosed())throw new IOException();
        return ReceiverSoap.response(r,player.handle(r));
    }
    @Override public void close(){
        try{server.close();}catch(IOException ignored){}
        if(ssdp!=null)ssdp.close();
        Socket s=current;if(s!=null)try{s.close();}catch(IOException ignored){}
    }
}
