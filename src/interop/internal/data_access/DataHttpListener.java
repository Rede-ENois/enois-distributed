package internal.data_access;
import com.sun.net.httpserver.*;
import application.protocol.*;
import internal.application.HttpFrames;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import java.util.Set;
public final class DataHttpListener implements AutoCloseable {
    private final InetSocketAddress address;
    private final DataHttpHandler handler;
    private final ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore admitted=new Semaphore(64);
    private HttpServer server;private boolean closed;
    public DataHttpListener(String host,int port,DataHttpHandler handler){HttpFrames.serverLimits();address=new InetSocketAddress(host,port);this.handler=handler;}
    public synchronized void start(){if(closed||server!=null)throw new IllegalStateException("DATA_STATE: listener started/closed");try{
        server=HttpServer.create(address,32);server.setExecutor(executor);server.createContext("/",this::serve);server.start();
    }catch(java.io.IOException e){throw new IllegalStateException("DATA_STATE: cannot bind listener",e);}}
    private void serve(HttpExchange exchange)throws java.io.IOException {
        boolean slot=false;
        try(exchange){
            slot=admitted.tryAcquire();if(!slot){HttpFrames.send(exchange,HttpFrames.response(503,"data API saturated\n"));return;}
            String path=exchange.getRequestURI().getRawPath();if(exchange.getRequestURI().getRawQuery()!=null)path+="?"+exchange.getRequestURI().getRawQuery();
            HttpResponse response;
            try{
                var request=HttpFrames.request(exchange,path).toBuilder();
                for(String name:Set.of("Range","X-Enois-User-Authorization"))for(String value:exchange.getRequestHeaders().getOrDefault(name,java.util.List.of()))request.addHeaders(Header.newBuilder().setName(name).setValue(value));
                response=HttpResponse.parseFrom(handler.handle(request.build().toByteArray()));
            }catch(IllegalArgumentException e){response=HttpFrames.response(413,"invalid or oversized data request\n");}
            catch(Exception e){response=HttpFrames.response(500,"data API internal failure\n");}
            for(var h:response.getHeadersList())if(Set.of("content-range","accept-ranges").contains(h.getName().toLowerCase(java.util.Locale.ROOT)))exchange.getResponseHeaders().set(h.getName(),h.getValue());
            HttpFrames.send(exchange,response);
        }finally{if(slot)admitted.release();}
    }
    public synchronized int port(){return server==null?address.getPort():server.getAddress().getPort();}
    public synchronized void close(){if(!closed){closed=true;if(server!=null)server.stop(0);executor.shutdownNow();}}
}
