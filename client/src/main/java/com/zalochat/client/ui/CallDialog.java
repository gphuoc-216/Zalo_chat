package com.zalochat.client.ui;

/** Giao diện chung cho cửa sổ cuộc gọi thoại và cuộc gọi video in-app. Chỉ dùng trên FX thread. */
interface CallDialog {
  void show();
  void setStatus(String text);
  void setRinging();
  void showInCallButtons();
  void setConnected();
  void close();
}
