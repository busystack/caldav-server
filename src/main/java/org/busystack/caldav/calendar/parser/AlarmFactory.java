package org.busystack.caldav.calendar.parser;

import net.fortuna.ical4j.model.Component;
import net.fortuna.ical4j.model.ComponentFactory;
import net.fortuna.ical4j.model.ComponentList;
import net.fortuna.ical4j.model.PropertyList;
import net.fortuna.ical4j.model.component.VAlarm;

/** Preserve RFC 9074 location children with the library's public VAlarm component API. */
final class AlarmFactory extends VAlarm.Factory {
  @Override
  public VAlarm createComponent(PropertyList properties, ComponentList<?> children) {
    var alarm = new Alarm(properties);
    alarm.setComponentList(new ComponentList<Component>(children.getAll()));
    return alarm;
  }

  private static final class Alarm extends VAlarm {
    Alarm(PropertyList properties) {
      super(properties);
    }

    @Override
    protected ComponentFactory<VAlarm> newFactory() {
      return new AlarmFactory();
    }
  }
}
