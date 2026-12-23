package com.tomato.support;
import com.tomato.common.ApiException;
import com.tomato.tracking.TrackingService;
import java.util.List;
import java.util.UUID;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
@Service
public class SupportService {
    private final JdbcTemplate jdbc; private final TrackingService tracking; private final DelayClassifier classifier; private final ObjectProvider<ChatClient.Builder> clients;
    public SupportService(JdbcTemplate jdbc,TrackingService tracking,DelayClassifier classifier,ObjectProvider<ChatClient.Builder> clients){this.jdbc=jdbc;this.tracking=tracking;this.classifier=classifier;this.clients=clients;}
    public SupportController.AskResponse ask(UUID customer,UUID orderId,String question){
        List<Fact> rows=jdbc.query("SELECT status,assigned_rider_id,dispatch_attempt FROM orders WHERE id=? AND customer_id=?",(rs,n)->new Fact(rs.getString(1),rs.getObject(2,UUID.class),rs.getInt(3)),orderId,customer);
        if(rows.isEmpty())throw new ApiException(404,"Order was not found"); Fact f=rows.getFirst();
        var eta=tracking.snapshot(orderId,customer).eta(); boolean located=f.rider()!=null&&eta.minutes()!=null;
        String reason=classifier.classify(f.status(),f.rider()!=null,located,f.attempt(),eta.minutes());
        var tools=new SupportTools(orderId,customer,jdbc,tracking,reason); String answer;
        try { ChatClient.Builder builder=clients.getIfAvailable(); if(builder==null)throw new IllegalStateException("Gemini chat client is unavailable"); answer=builder.build().prompt().system("Answer using the provided order tools only. Do not invent order facts.").user(question).tools(tools).call().content(); if(answer==null||answer.isBlank())throw new IllegalStateException("Gemini returned an empty answer"); }
        catch(RuntimeException ex){answer=template(f.status(),reason,eta.minutes());}
        return new SupportController.AskResponse(answer,f.status(),reason,eta.minutes());
    }
    private String template(String status,String reason,Integer eta){return "Your order is currently "+status+". "+(eta==null?"An ETA is not available yet.":"The estimated time is about "+eta+" minutes.")+" Delay classification: "+reason.replace('_',' ').toLowerCase()+".";}
    public record Fact(String status,UUID rider,int attempt){}
}
