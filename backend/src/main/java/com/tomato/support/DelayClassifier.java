package com.tomato.support;
import org.springframework.stereotype.Component;
@Component
public class DelayClassifier {
    public String classify(String status,boolean assigned,boolean locationAvailable,int attempts,Integer eta) {
        if(assigned&&!locationAvailable)return "LOCATION_UPDATE_FAILURE";
        if("PICKED_UP".equals(status)&&eta!=null&&eta>30)return "DELIVERY_TRAVEL_DELAY";
        if("READY".equals(status)&&!assigned&&attempts>0)return "RIDER_UNAVAILABILITY";
        if("READY".equals(status)&&!assigned)return "RIDER_ASSIGNMENT_DELAY";
        if("ACCEPTED".equals(status)&&eta!=null&&eta>30)return "RESTAURANT_PREPARATION_DELAY";
        return "UNKNOWN";
    }
}
