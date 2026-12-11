package com.ysj.photorecall;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * photo-recall 启动类。
 *
 * <p>项目的唯一价值主张：打开就能看到"过去的今天"，零输入、零决策。
 * 所以服务端所有复杂度都在"照片的存储、去重、按天取数"上，不在业务编排上。</p>
 */
@SpringBootApplication
@EnableScheduling
public class PhotoRecallApplication {

    public static void main(String[] args) {
        SpringApplication.run(PhotoRecallApplication.class, args);
    }
}
